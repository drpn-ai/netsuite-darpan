package netsuite.reconciliation.orders

import darpan.common.BoundedDecimal
import darpan.facade.common.OutboundHttpPolicy
import darpan.reconciliation.flowchart.LifecycleStageCompiler
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.CompileStatic

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.regex.Pattern

/**
 * SuiteQL extraction logic for NetSuite reconciliation sources (DAR-BE-032, generalized by
 * DAR-BE-044).
 *
 * WHY SuiteQL rather than a RESTlet: measured against a live account on 2026-09-02, SuiteQL returns
 * 1000 rows per page (the documented ceiling, honoured) at ~880 rows/sec, so a 161k-order month
 * enumerates in about three minutes. A RESTlet would need a SuiteScript record, a deployment and a
 * role grant inside the CLIENT's production NetSuite, and buys nothing for a presence check. The
 * OAuth2 M2M profile Darpan already models covers it: NsAuthConfig.scope defaults to
 * "restlets rest_webservices".
 *
 * WHAT DAR-BE-044 CHANGED. The record type, the selected columns and the join key used to be
 * constants here, which meant every new NetSuite pair needed its own systemEnumId, connector row and
 * extract service — four more of each for the within-NetSuite pairs, deepening the
 * endpoint-as-system overload DAR-BE-024 exists to retire. They now arrive as a SPEC read from
 * NsSuiteQlSourceQuery, so one connector row serves every NetSuite pair and a new pair is
 * configuration. Nothing about the transport, paging, window or record contract moved.
 *
 * Everything here is pure so it is unit-testable without Moqui or a NetSuite account; the HTTP
 * exchange lives in the service edge script.
 */
@CompileStatic
class NsSuiteQlOrderSupport {

    /** NetSuite's documented SuiteQL page ceiling. A larger limit is silently capped server-side. */
    static final int MAX_PAGE_SIZE = 1000

    /** Origin values for the operator-facing exclusion rule; see mapRowToRecord. */
    static final String ORIGIN_HOTWAX = "HOTWAX"
    static final String ORIGIN_NETSUITE_NATIVE = "NETSUITE_NATIVE"

    /** Safety ceiling on paging so a source stuck on hasMore=true cannot spin forever. */
    static final int DEFAULT_MAX_PAGES = 2000

    /**
     * DAR-OPS-029 S41a (OC109). The row keys a paged query selects its page key under (the query's ORDER BY columns), so the next
     * page can ask for the rows after the last one read. A query ordered by two columns (SALES_LINES: t.id, tl.id) uses both.
     */
    static final String PAGE_KEY = "darpan_page_key"
    static final String PAGE_KEY_2 = "darpan_page_key2"

    /** Same allow-list the inventory path enforces; SuiteQL lives on the suitetalk host. */
    static final List<String> NETSUITE_HOST_SUFFIXES = [".suitetalk.api.netsuite.com", ".app.netsuite.com"]

    /** Defaults matching the transaction shape every NetSuite transaction pair starts from. */
    static final String DEFAULT_FROM_TABLE = "transaction"

    /**
     * VETTED QUERY TEMPLATES (DAR-BE-053). The SHAPES live here, in code; configuration picks one and
     * names its record types.
     *
     * WHY NOT A QUERY COLUMN. Every within-NetSuite chain check is an anti-join across the transaction
     * LINK TABLE, which the assembled-parts model had no slot for. But DAR-BE-044 refused raw query text
     * for two reasons that still hold: the window bounds are interpolated as TEXT rather than bound as
     * parameters, and `ORDER BY id` is the page key every read pages by (eachPage). A free-form SELECT would put both
     * in operator hands. Templates keep every interpolated fragment identifier-checked and keep the
     * ordering out of configuration, at the cost of only ever expressing shapes that were shipped.
     */
    static final String TEMPLATE_RECORDS = "RECORDS"
    /** Parent rows with NO linked child of a given type — "orders that never shipped". */
    static final String TEMPLATE_LINKED_CHILD_ABSENT = "LINKED_CHILD_ABSENT"
    /** Parent rows WITH one linked child type and WITHOUT another — "shipped but never billed". */
    static final String TEMPLATE_LINKED_CHILD_PRESENT_ABSENT = "LINKED_CHILD_PRESENT_ABSENT"
    /**
     * Parent rows with NO linked child of a given type that a stage exception excuses (DAR-UI-050): the Store Pickup
     * orders with no fulfillment. A lifecycle gives them their own place rather than counting them as past the stage.
     * With no exception it finds nothing.
     */
    static final String TEMPLATE_LINKED_CHILD_EXCUSED = "LINKED_CHILD_EXCUSED"
    /**
     * Records whose fields match conditions (DAR-UI-050): a finding a person writes for a lifecycle stage, e.g. "Items
     * Backordered more than 0". Asked of the records that reached the stage; every condition must hold.
     */
    static final String TEMPLATE_RECORDS_MATCHING = "RECORDS_MATCHING"
    /**
     * Parent rows WITH a linked child of a given type (DAR-UI-050). The lifecycle builder gives every place its
     * own question so each opens its records; "shipped, never billed" is the no-invoice orders that DO have a
     * fulfillment, and only an EXISTS-only shape can return exactly those rows.
     */
    static final String TEMPLATE_LINKED_CHILD_PRESENT = "LINKED_CHILD_PRESENT"
    /**
     * STATE_CONTRADICTION asks the question the other templates only approximate: does the order's own
     * STATUS agree with its transaction chain? The status is NetSuite's claim about state and the chain
     * is the evidence; a finding is a disagreement, not merely a missing child.
     *
     * Why that matters, measured on gorjana 2026-09-29 over two days and 8,882 orders: a plain
     * "no ItemShip" check returned 1042 findings for yesterday, every one status B — orders NetSuite
     * itself records as Pending Fulfillment, with 0 past their promised ship date. Nothing was wrong
     * with any of them. Meanwhile 53 (Aug 1) and 26 (Sep 28) orders sat at status G — invoiced in
     * 100% of 8,882 cases, so unambiguously Billed — with no fulfillment at all, and the line-level
     * triage gate was discarding exactly those as "no fulfillable line".
     */
    static final String TEMPLATE_STATE_CONTRADICTION = "STATE_CONTRADICTION"
    /**
     * One record per KEYED sales-order line, keyed by the header join key plus a configured line key
     * (tri-system order runs, D6). The OMS and Shopify legs reconcile at line grain; a header-grain
     * NetSuite extract cannot say WHICH line of an order failed to ship.
     *
     * The line-key gate is the only line gate, and that is measured, not assumed (gorjana, 2026-09-30).
     * It drops shipping, payment and tax-variance lines and kit components, none of which carry the hc
     * line id. A first cut also gated on `fulfillable = 'T'`, and the first live run showed why that is
     * wrong: e-gift cards are NonInvtPart lines with fulfillable 'F' that NetSuite nevertheless records
     * as shipped, so every gift-card line read as "completed in OMS, never shipped" - 73 false findings
     * over two days. Discount lines DO carry their parent's line id; the template projects itemType so
     * a rule set excludes them by name rather than by a gate nobody can see.
     */
    static final String TEMPLATE_SALES_LINES = "SALES_LINES"
    /**
     * DAR-BE-157. Every non-inactive stock item, kit and non-inventory item, whatever its age, with a live flag: new, or used,
     * i.e. on a HotWax order line, a transfer order line or a purchase order line, in the last ACTIVE_ITEM_DAYS (Aditi
     * 2026-10-29: "the item must have been used within the last year in NS"); usedTransactionTypes narrows which. Not
     * windowed: presence is a whole-catalogue question, so a product missing since August never falls inside a day's window.
     * Quiet items are still read (live N) so a run can exclude them and its conclusions can still say why HotWax has one.
     * Proven on gorjana 2026-10-29: 9,312 items in 10 s. NonInvtPart is read too: HotWax sells 110 of them (packaging,
     * glue dots) as finished goods, which matched nothing without it; the rest are NetSuite's own accounting lines.
     */
    static final String TEMPLATE_ACTIVE_ITEMS = "ACTIVE_ITEMS"
    static final List<String> ACTIVE_ITEM_TYPES = ["InvtPart", "Kit", "NonInvtPart"].asImmutable()
    static final int ACTIVE_ITEM_DAYS = 365
    /**
     * Use is counted only on what HotWax sees (Aditi 2026-10-29): a sales order HotWax sent (it carries the HotWax order id)
     * or a transfer order (HotWax imports them). A NetSuite-only order, such as gorjana's gifting orders, never brings
     * its item to HotWax. The column is the HotWax integration's own, on every tenant it serves.
     */
    static final String HOTWAX_ORDER_ID_COLUMN = "custbody_hc_order_id"
    /**
     * Aditi 2026-10-29: "dont miss out on recent new products in NS... the gap we are looking into is primarily that new
     * products in NS didnt make it HC in time and the PO came first, causing the PO to fail". An item created in these
     * days is live before anything uses it; purchase orders count as use, since HotWax receives them.
     */
    static final int NEW_ITEM_DAYS = 90
    /**
     * The order types whose lines make an item used (usedTransactionTypes; blank = all). SalesOrd counts only an order HotWax
     * sent. Measured on gorjana 2026-10-29: the year of HotWax sales-order lines is 447 s, transfer and purchase orders 19 s,
     * so a daily run counts those two and leaves the sales orders to a weekly one.
     */
    static final List<String> ACTIVE_ITEM_USE_TYPES = ["SalesOrd", "TrnfrOrd", "PurchOrd"].asImmutable()
    private static final List<String> ACTIVE_ITEM_COLUMNS = ["id", "itemid", "itemtype", "created", "live"].asImmutable()
    private static final List<String> QUERY_TEMPLATES =
            [TEMPLATE_RECORDS, TEMPLATE_LINKED_CHILD_ABSENT, TEMPLATE_LINKED_CHILD_PRESENT_ABSENT,
             TEMPLATE_LINKED_CHILD_PRESENT, TEMPLATE_LINKED_CHILD_EXCUSED, TEMPLATE_RECORDS_MATCHING, TEMPLATE_STATE_CONTRADICTION,
             TEMPLATE_SALES_LINES, TEMPLATE_ACTIVE_ITEMS].asImmutable()
    private static final List<String> LINK_TEMPLATES =
            [TEMPLATE_LINKED_CHILD_ABSENT, TEMPLATE_LINKED_CHILD_PRESENT_ABSENT, TEMPLATE_LINKED_CHILD_EXCUSED].asImmutable()

    /**
     * Transaction-to-transaction linkage lives in a link table, NOT in a `createdfrom` column on
     * `transaction` — NetSuite answers `Unknown identifier 'createdfrom'` there (measured against gorjana
     * 2026-09-17). Hardcoded rather than configured: it is the data model, not a choice.
     */
    private static final String LINK_TABLE = "nexttransactionlink"
    static final String DEFAULT_DATE_COLUMN = "trandate"

    /**
     * DAR-BE-318 plan 3b-1 (rulings 3b1-4, 3b1-5, P3b1-12, P3b1-14). A dataset (a tenant's kept copy) reads a query in full on
     * its dateColumn and then daily by what changed: the transactions whose header lastmodifieddate OR any of whose lines'
     * linelastmodifieddate is at or after the mark. Every record of such a read carries CHANGE_STAMP_FIELD, the later of the
     * two stamps as a UTC instant, which the copy merges by. Only these templates can be kept that way: every other one
     * selects a record by other transactions (a linked child, a status against its chain, a written finding over derived
     * columns) or has no window, and neither stamp of the record moves when those do.
     */
    static final String CHANGE_STAMP_FIELD = "darpanStamp"
    static final List<String> KEPT_COPY_TEMPLATES = [TEMPLATE_RECORDS, TEMPLATE_SALES_LINES].asImmutable()
    /**
     * The SuiteQL session's zone: TO_DATE reads a day's midnight in it, and TO_CHAR writes a date column's wall clock in it
     * (spec 4a; probed read-only on 2026-11-20). The raw date columns come back day-only (MM/DD/YYYY), so the stamps are
     * read through TO_CHAR to the second and placed in this zone. Residual: in the hour clocks fall back (first Sunday of
     * November) a wall-clock time is read with the earlier offset, so an edit in the repeated hour can stamp up to an hour
     * early and lose to an earlier edit's stamp until the next full read. The real zone is the integration user's NetSuite
     * preference; a constant serves while one account keeps a copy.
     */
    static final java.time.ZoneId SESSION_ZONE = java.time.ZoneId.of("America/Los_Angeles")
    private static final String STAMP_FORMAT = "YYYY-MM-DD HH24:MI:SS"
    private static final java.time.format.DateTimeFormatter STAMP_PARSER = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private static final String HEADER_STAMP_KEY = "darpan_header_stamp"
    private static final String LINE_STAMP_KEY = "darpan_line_stamp"

    /**
     * THE VALIDATION BELOW IS NEW SURFACE, NOT CEREMONY. The window bounds are interpolated into
     * SuiteQL text rather than bound as parameters (NetSuite's query endpoint takes a string), which
     * is why requireIsoDate has always existed. While the table, record type and columns were compile
     * time constants they were trivially safe. Reading them from NsSuiteQlSourceQuery puts them on
     * that same interpolation path with an operator at the other end, so each one is checked to be an
     * identifier — or, for a column, an identifier-shaped expression — before it can reach the query.
     */
    private static final Pattern IDENTIFIER = ~/[A-Za-z_][A-Za-z0-9_]*/

    /**
     * A column is either a bare identifier or a single function call over identifiers and quoted
     * literals, optionally aliased: TO_CHAR(trandate, 'YYYY-MM-DD') AS trandate. Nested parentheses
     * are not matched, so a subquery cannot be expressed even before the keyword check below.
     */
    private static final Pattern COLUMN_EXPRESSION =
            ~/[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)?(\s*\(\s*[A-Za-z0-9_,'\- \/:.]*\s*\))?(\s+[Aa][Ss]\s+[A-Za-z_][A-Za-z0-9_]*)?/

    /** Belt and braces beside the shape check: no statement breaks, no comment starts. */
    private static final List<String> FORBIDDEN_SEQUENCES = [";", "--", "/*", "*/"]

    /**
     * Rejected anywhere in a configured fragment. The shape patterns above already refuse these, but
     * a keyword check states the intent directly and survives a later loosening of the pattern.
     */
    private static final Pattern FORBIDDEN_KEYWORDS =
            ~/(?i).*\b(select|from|where|union|join|insert|update|delete|drop|alter|exec)\b.*/

    /**
     * Derives the SuiteQL endpoint from the auth profile's token URL so the account id is configured
     * exactly once. Validating here (rather than trusting the stored row) is the SSRF backstop: a
     * NsAuthConfig mutated out-of-band could otherwise aim a valid bearer token at any host.
     */
    static String suiteQlUrlFromTokenUrl(String tokenUrl) {
        String raw = tokenUrl?.trim()
        if (!raw) throw new IllegalArgumentException("NsAuthConfig tokenUrl is required to derive the SuiteQL endpoint")
        def check = OutboundHttpPolicy.validate(raw, NETSUITE_HOST_SUFFIXES)
        if (!check.ok) throw new IllegalArgumentException("NetSuite token URL blocked by outbound policy: ${check.error}")
        String host = URI.create(raw).host
        return "https://${host}/services/rest/query/v1/suiteql".toString()
    }

    /**
     * Normalizes a NsSuiteQlSourceQuery row plus its NsSuiteQlSourceQueryField rows into the spec the
     * rest of this class takes, validating every fragment that reaches the query text.
     *
     * Field order is the operator's (sequenceNum), because the SELECT list is also the thing an
     * operator reads back when checking what a side projects.
     */
    static Map<String, Object> normalizeSpec(Map<String, Object> query, List<Map<String, Object>> fields) {
        if (query == null) throw new IllegalArgumentException("NsSuiteQlSourceQuery row is required")

        String recordType = text(query.get("recordType"))
        if (!recordType) throw new IllegalArgumentException("NsSuiteQlSourceQuery.recordType is required")
        // TIGHTENED FROM requireSafeFragment TO requireIdentifier (DAR-BE-053). A "safe fragment" allows
        // BALANCED quotes and does not forbid OR, so `ItemShip' OR '1'='1` passed every check and
        // widened `type = '<recordType>'` to every transaction type in the account — a read-only scope
        // escalation from an operator-editable field. Every NetSuite record-type code is alphanumeric
        // (SalesOrd, ItemShip, CustInvc, RtnAuth, CustCred, CustRfnd, CashSale, ItemRcpt), so the
        // stricter check refuses nothing legitimate.
        requireIdentifier(recordType, "recordType")

        String fromTable = text(query.get("fromTable")) ?: DEFAULT_FROM_TABLE
        requireIdentifier(fromTable, "fromTable")

        String dateColumn = text(query.get("dateColumn")) ?: DEFAULT_DATE_COLUMN
        requireIdentifier(dateColumn, "dateColumn")

        List<Map<String, Object>> rawFields = (fields ?: []) as List<Map<String, Object>>
        if (rawFields.isEmpty()) {
            throw new IllegalArgumentException("NsSuiteQlSourceQuery ${query.get('nsSuiteQlSourceQueryId')} " +
                    "has no field mappings, so it would select nothing and project nothing")
        }

        List<Map<String, Object>> normalized = rawFields
                .sort { Map<String, Object> f -> ((Number) (f.get("sequenceNum") ?: 0)).intValue() }
                .collect { Map<String, Object> f ->
                    String recordFieldName = text(f.get("recordFieldName"))
                    String sourceColumn = text(f.get("sourceColumn"))
                    if (!recordFieldName) throw new IllegalArgumentException("a field mapping is missing recordFieldName")
                    if (!sourceColumn) {
                        throw new IllegalArgumentException("field mapping ${recordFieldName} is missing sourceColumn")
                    }
                    requireIdentifier(recordFieldName, "recordFieldName")
                    requireColumnExpression(sourceColumn, "sourceColumn for ${recordFieldName}")
                    // DAR-BE-453: refused at save, not at the run's read.
                    if (ADDRESSEE_ANY.matcher(sourceColumn.trim()).matches() && !ADDRESSEE.matcher(sourceColumn.trim()).matches()) {
                        throw new IllegalArgumentException("ADDRESSEE names billingaddress and/or shippingaddress, then AS a name; " +
                                "${recordFieldName} maps to: ${sourceColumn}")
                    }
                    String alias = text(f.get("sourceColumnAlias")) ?: impliedAlias(sourceColumn)
                    requireIdentifier(alias, "sourceColumnAlias for ${recordFieldName}")
                    return [recordFieldName: recordFieldName, sourceColumn: sourceColumn, rowKey: alias] as Map<String, Object>
                } as List<Map<String, Object>>

        String joinKeyFieldName = text(query.get("joinKeyFieldName"))
        String joinKeyRowKey = null
        if (joinKeyFieldName) {
            Map<String, Object> joinField = normalized.find { it.get("recordFieldName") == joinKeyFieldName }
            if (joinField == null) {
                throw new IllegalArgumentException("joinKeyFieldName ${joinKeyFieldName} is not one of the mapped " +
                        "record fields ${normalized.collect { it.get('recordFieldName') }}")
            }
            joinKeyRowKey = (String) joinField.get("rowKey")
        }

        String queryTemplate = (text(query.get("queryTemplate")) ?: TEMPLATE_RECORDS).toUpperCase()
        // DAR-OPS-029 S41a (QA D3): RECORDS sorts and pages by the bare name id (eachPage). A field aliased id that is not the id
        // column would make ORDER BY id sort by that alias while the page key reads the real id, and rows would be skipped.
        if (queryTemplate == TEMPLATE_RECORDS) {
            Map<String, Object> aliasedId = normalized.find { it.get("rowKey") == "id" && ((String) it.get("sourceColumn")).trim() != "id" }
            if (aliasedId) {
                throw new IllegalArgumentException("Field ${aliasedId.get('recordFieldName')} is read AS id from ${aliasedId.get('sourceColumn')}; " +
                        "a ${TEMPLATE_RECORDS} query sorts and pages by its id column, so only id may be read as id")
            }
        }
        if (!QUERY_TEMPLATES.contains(queryTemplate)) {
            // Deliberately not defaulting to RECORDS: a typo'd template would silently run a plain
            // windowed extract and report every row as a finding.
            throw new IllegalArgumentException("NsSuiteQlSourceQuery ${query.get('nsSuiteQlSourceQueryId')} " +
                    "has unsupported queryTemplate ${query.get('queryTemplate')}. Supported values: ${QUERY_TEMPLATES.join(', ')}")
        }
        boolean linkTemplate = LINK_TEMPLATES.contains(queryTemplate)
        if (queryTemplate == TEMPLATE_ACTIVE_ITEMS) {
            if (fromTable != "item") {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} reads the item table, so fromTable must be item, got: ${fromTable}")
            }
            // The template's own columns are fixed; any other field is one of the tenant's item columns (gorjana's Active
            // Status, custitem1), already checked by requireColumnExpression above and emitted after the template's.
        }
        // Guarded like lineKeyColumn: an EntityValue whose entity predates the column throws on a bare get.
        String usedTypesText = query.containsKey("usedTransactionTypes") ? text(query.get("usedTransactionTypes")) : null
        List<String> usedTransactionTypes = usedTypesText ? usedTypesText.split(",")*.trim().findAll { it } as List<String> : ACTIVE_ITEM_USE_TYPES
        if (usedTypesText && queryTemplate != TEMPLATE_ACTIVE_ITEMS) {
            throw new IllegalArgumentException("usedTransactionTypes is only meaningful on ${TEMPLATE_ACTIVE_ITEMS}; queryTemplate is ${queryTemplate}")
        }
        if (!usedTransactionTypes || !ACTIVE_ITEM_USE_TYPES.containsAll(usedTransactionTypes)) {
            throw new IllegalArgumentException("usedTransactionTypes must be some of ${ACTIVE_ITEM_USE_TYPES}, got: ${usedTypesText}")
        }

        // Read through containsKey, never a bare get: the row may be a Moqui EntityValue, whose get()
        // THROWS on a field its entity does not declare, and a deployment whose entity predates this
        // column must keep running every other template. containsKey answers false there.
        String lineKeyColumn = query.containsKey("lineKeyColumn") ? text(query.get("lineKeyColumn")) : null
        if (queryTemplate == TEMPLATE_SALES_LINES) {
            // The template joins transactionline to its TRANSACTION, like the link templates.
            if (fromTable != DEFAULT_FROM_TABLE) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} joins transactionline to " +
                        "its transaction, so fromTable must be ${DEFAULT_FROM_TABLE}, got: ${fromTable}")
            }
            if (!lineKeyColumn) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} requires lineKeyColumn: " +
                        "the transactionline column that names the line on the other side")
            }
            requireIdentifier(lineKeyColumn, "lineKeyColumn")
            // A line with no order to belong to cannot be matched, and the query gates on the join
            // key's column, so there has to be one.
            if (!joinKeyRowKey) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} requires joinKeyFieldName: " +
                        "lines are matched under their order's header key")
            }
            // Header columns are emitted as t.<col>, which only means something for a bare column.
            // Expressions are refused rather than rewritten: a named column list carrying
            // BUILTIN.DISPLAY(...) came back as an opaque 400 from gorjana where plain columns worked.
            // DAR-UI-080: LINKED_RECORDS is an exception, a sub-select over the line's order; DAR-UI-081: LINE_LINKED,
            // one over the line itself; DAR-BE-344: LINE_SUM / LINE_ITEMS, over the order's lines (a line held by a
            // backordered sibling).
            normalized.each { Map<String, Object> f ->
                String col = ((String) f.get("sourceColumn")).trim()
                if (!IDENTIFIER.matcher(col).matches() && !orderSubSelect(col) && !LINE_LINKED.matcher(col).matches()) {
                    throw new IllegalArgumentException("${TEMPLATE_SALES_LINES} fields must be bare header " +
                            "columns; ${f.get('recordFieldName')} maps to the expression: ${col}")
                }
            }
        } else if (normalized.any { LINE_LINKED.matcher(((String) it.get("sourceColumn")).trim()).matches() }) {
            throw new IllegalArgumentException("LINE_LINKED reads a line, so it is only meaningful on ${TEMPLATE_SALES_LINES}; " +
                    "queryTemplate is ${queryTemplate}")
        } else if (lineKeyColumn) {
            // Refused rather than ignored, like every other template-specific attribute here.
            throw new IllegalArgumentException("lineKeyColumn is only meaningful on " +
                    "${TEMPLATE_SALES_LINES}; queryTemplate is ${queryTemplate}")
        }

        String absentChildRecordType = text(query.get("absentChildRecordType"))
        String presentChildRecordType = text(query.get("presentChildRecordType"))
        if (linkTemplate) {
            // The link table relates TRANSACTIONS. Pointing a link template at another table assembles
            // a query that parses and means nothing.
            if (fromTable != DEFAULT_FROM_TABLE) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} reads the ${LINK_TABLE} " +
                        "link table, which relates transactions, so fromTable must be ${DEFAULT_FROM_TABLE}, got: ${fromTable}")
            }
            if (!absentChildRecordType) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} requires absentChildRecordType")
            }
            requireIdentifier(absentChildRecordType, "absentChildRecordType")
        } else if (absentChildRecordType) {
            throw new IllegalArgumentException("absentChildRecordType is only meaningful on " +
                    "${LINK_TEMPLATES.join(' or ')}; queryTemplate is ${queryTemplate}")
        }
        if (queryTemplate == TEMPLATE_LINKED_CHILD_PRESENT && fromTable != DEFAULT_FROM_TABLE) {
            throw new IllegalArgumentException("queryTemplate ${queryTemplate} reads the ${LINK_TABLE} " +
                    "link table, which relates transactions, so fromTable must be ${DEFAULT_FROM_TABLE}, got: ${fromTable}")
        }
        if (queryTemplate == TEMPLATE_LINKED_CHILD_PRESENT_ABSENT || queryTemplate == TEMPLATE_LINKED_CHILD_PRESENT) {
            if (!presentChildRecordType) {
                throw new IllegalArgumentException("queryTemplate ${queryTemplate} requires presentChildRecordType")
            }
            requireIdentifier(presentChildRecordType, "presentChildRecordType")
        } else if (presentChildRecordType) {
            // Rejected rather than ignored: silently dropping it is how an operator comes to believe a
            // filter is applied that is not.
            throw new IllegalArgumentException("presentChildRecordType is only meaningful on " +
                    "${TEMPLATE_LINKED_CHILD_PRESENT_ABSENT} or ${TEMPLATE_LINKED_CHILD_PRESENT}; queryTemplate is ${queryTemplate}")
        }
        boolean requireFulfillableOpenLine = "Y".equalsIgnoreCase(text(query.get("requireFulfillableOpenLine")) ?: "N")
        if (requireFulfillableOpenLine && queryTemplate == TEMPLATE_SALES_LINES) {
            // An order-level "has an open fulfillable line" gate would silently drop the fulfilled lines
            // this template exists to compare.
            throw new IllegalArgumentException("requireFulfillableOpenLine is not meaningful on " +
                    "${TEMPLATE_SALES_LINES}, which emits every keyed line")
        }
        // Read as a VALUE, never for truth: "N" is a non-empty String and therefore truthy in Groovy.
        // Status codes reach interpolated SQL, so they are format-enforced rather than escaped — the
        // same decision recordType took after `ItemShip' OR '1'='1` widened a type predicate.
        List<String> pendingStates = parseStatusList(query.get("pendingStates"), "pendingStates")
        List<String> statesExpectingShipment = parseStatusList(query.get("statesExpectingShipment"), "statesExpectingShipment")
        List<String> statesExpectingInvoice = parseStatusList(query.get("statesExpectingInvoice"), "statesExpectingInvoice")
        List<String> disallowedStates = parseStatusList(query.get("disallowedStates"), "disallowedStates")
        if (queryTemplate == TEMPLATE_STATE_CONTRADICTION && pendingStates.isEmpty()
                && statesExpectingShipment.isEmpty() && statesExpectingInvoice.isEmpty()
                && disallowedStates.isEmpty()) {
            // With no expectations every order matches, which is not a reconciliation.
            throw new IllegalArgumentException("${TEMPLATE_STATE_CONTRADICTION} needs at least one of " +
                    "pendingStates, statesExpectingShipment, statesExpectingInvoice or disallowedStates; " +
                    "with none set it would report every order in the window")
        }
        if (queryTemplate != TEMPLATE_STATE_CONTRADICTION
                && (pendingStates || statesExpectingShipment || statesExpectingInvoice || disallowedStates)) {
            throw new IllegalArgumentException("status expectations are only meaningful on " +
                    "${TEMPLATE_STATE_CONTRADICTION}; queryTemplate is ${queryTemplate}")
        }
        // OC199: refused wherever no branch reads it, like requireOverdueShipDate. Every linked-child template appends the
        // line gate, and STATE_CONTRADICTION's shipment branch carries it; RECORDS, RECORDS_MATCHING, ACTIVE_ITEMS and a
        // state map with no shipment expectation would silently drop it.
        if (requireFulfillableOpenLine && !(queryTemplate in LINK_TEMPLATES || queryTemplate == TEMPLATE_LINKED_CHILD_PRESENT
                || (queryTemplate == TEMPLATE_STATE_CONTRADICTION && statesExpectingShipment))) {
            throw new IllegalArgumentException("requireFulfillableOpenLine is only meaningful on a linked-child template or on " +
                    "${TEMPLATE_STATE_CONTRADICTION} with statesExpectingShipment; queryTemplate is ${queryTemplate}")
        }

        List<String> overdueExcludedShipMethods = parseShipMethodList(
                query.get("overdueExcludedShipMethods"), "overdueExcludedShipMethods")
        if (overdueExcludedShipMethods && queryTemplate == TEMPLATE_SALES_LINES) {
            throw new IllegalArgumentException("overdueExcludedShipMethods is not meaningful on " +
                    "${TEMPLATE_SALES_LINES}; queryTemplate is ${queryTemplate}")
        }
        // OC199: only the overdue (pendingStates) branch excludes collection methods; anywhere else it would be dropped.
        if (overdueExcludedShipMethods && !(queryTemplate == TEMPLATE_STATE_CONTRADICTION && pendingStates)) {
            throw new IllegalArgumentException("overdueExcludedShipMethods is only meaningful on ${TEMPLATE_STATE_CONTRADICTION} " +
                    "with pendingStates (the overdue branch); queryTemplate is ${queryTemplate}")
        }

        boolean requireOverdueShipDate = "Y".equalsIgnoreCase(text(query.get("requireOverdueShipDate")) ?: "N")
        if (requireOverdueShipDate && !(queryTemplate in LINK_TEMPLATES)) {
            // Refused rather than ignored, like the child types above: silently dropping a gate is how
            // an operator comes to believe a run is filtered when it is not.
            throw new IllegalArgumentException("requireOverdueShipDate is only meaningful on " +
                    "${LINK_TEMPLATES.join(' or ')}; queryTemplate is ${queryTemplate}")
        }

        // A SCOPE qualifier rather than an expectation: it says which records the check is about
        // ("invoices that came from a sales order"), where the state lists say what is wrong with
        // them. Only STATE_CONTRADICTION reads it today; refused elsewhere rather than ignored, the
        // same call taken for requireOverdueShipDate.
        String requireParentRecordType = text(query.get("requireParentRecordType"))
        if (requireParentRecordType) {
            requireIdentifier(requireParentRecordType, "requireParentRecordType")
            if (queryTemplate != TEMPLATE_STATE_CONTRADICTION) {
                throw new IllegalArgumentException("requireParentRecordType is only meaningful on " +
                        "${TEMPLATE_STATE_CONTRADICTION}; queryTemplate is ${queryTemplate}")
            }
        }

        // A FLOOR, not an expectation: below it the record is not worth an operator's attention.
        // Measured on gorjana 2026-09-01, 257 of 272 open invoices owed under $1 — rounding
        // residue, the same false-positive floor the exchange exclusion has. Column and threshold
        // are required together; a threshold with no column would silently gate nothing.
        String amountColumn = text(query.get("amountColumn"))
        String minAmount = text(query.get("minAmount"))
        if (amountColumn || minAmount) {
            if (!amountColumn) {
                throw new IllegalArgumentException("minAmount ${minAmount} needs amountColumn: " +
                        "a threshold with no column to read would gate nothing and report success")
            }
            if (!minAmount) {
                throw new IllegalArgumentException("amountColumn ${amountColumn} needs minAmount: " +
                        "naming a column with no floor would gate nothing and report success")
            }
            requireIdentifier(amountColumn, "amountColumn")
            if (!(minAmount ==~ /\d{1,12}(\.\d{1,4})?/)) {
                throw new IllegalArgumentException("minAmount must be a non-negative decimal " +
                        "(it is interpolated into SuiteQL, not bound), got: ${minAmount}")
            }
            if (queryTemplate != TEMPLATE_STATE_CONTRADICTION) {
                throw new IllegalArgumentException("amountColumn/minAmount are only meaningful on " +
                        "${TEMPLATE_STATE_CONTRADICTION}; queryTemplate is ${queryTemplate}")
            }
        }

        String originFieldName = text(query.get("originFieldName"))
        if (originFieldName) {
            requireIdentifier(originFieldName, "originFieldName")
            if (!joinKeyRowKey) {
                throw new IllegalArgumentException("originFieldName ${originFieldName} needs joinKeyFieldName: " +
                        "a record's origin is decided by whether the join key's column was populated")
            }
        }

        // DAR-UI-050. Stage exceptions: a record that one of them names counts as having the stage. Each is a field and
        // the values that waive it; a stage may hold several (Shipping Method Store Pickup, Item GFT-CP).
        List<Map<String, Object>> waiveRules = parseWaiveRules(query.get("waiveRules"))
        // DAR-UI-050. A written finding's conditions; only RECORDS_MATCHING takes them, and it needs at least one.
        List<Map<String, Object>> matchRules = parseMatchRules(query.containsKey("matchRules") ? query.get("matchRules") : null)
        if (queryTemplate == TEMPLATE_RECORDS_MATCHING && !matchRules) {
            throw new IllegalArgumentException("queryTemplate ${TEMPLATE_RECORDS_MATCHING} needs matchRules")
        }
        if (matchRules && queryTemplate != TEMPLATE_RECORDS_MATCHING) {
            throw new IllegalArgumentException("matchRules are only meaningful on ${TEMPLATE_RECORDS_MATCHING}; queryTemplate is ${queryTemplate}")
        }
        if (queryTemplate == TEMPLATE_RECORDS_MATCHING && fromTable != DEFAULT_FROM_TABLE) {
            throw new IllegalArgumentException("queryTemplate ${queryTemplate} reads transactions, so fromTable must be ${DEFAULT_FROM_TABLE}")
        }
        if (waiveRules && !(queryTemplate in [TEMPLATE_LINKED_CHILD_ABSENT, TEMPLATE_LINKED_CHILD_PRESENT, TEMPLATE_LINKED_CHILD_EXCUSED])) {
            throw new IllegalArgumentException("waiveRules are only meaningful on ${TEMPLATE_LINKED_CHILD_ABSENT}, " +
                    "${TEMPLATE_LINKED_CHILD_PRESENT} or ${TEMPLATE_LINKED_CHILD_EXCUSED}; queryTemplate is ${queryTemplate}")
        }
        // DAR-BE-073. How a stage is reached: the link table unless named here, by the child record type it applies to.
        Map<String, Map> stageReach = parseStageReach(query.containsKey("stageReach") ? query.get("stageReach") : null)
        List<String> asked = [absentChildRecordType, presentChildRecordType].findAll { it }
        // DAR-UI-052. A composite stage (Settled) is no NetSuite type: it is only ever asked through its alternatives.
        asked.findAll { LifecycleStageCompiler.isComposite(it) && !stageReach.containsKey(it) }.each { String composite ->
            throw new IllegalArgumentException("${composite} is reached only through its stageReach anyOf, which this query does not carry")
        }
        stageReach.keySet().each { String childType ->
            if (!asked.contains(childType)) {
                throw new IllegalArgumentException("stageReach names ${childType}, which this query does not ask about " +
                        "(it asks about ${asked ?: 'no stage'})")
            }
        }

        // DAR-BE-111. Which OMS config to ask, and which mapped field holds the OMS order id, for each record's HotWax
        // status (extractNetSuiteOrders asks it page by page). Both or neither; read through containsKey, as above.
        String omsStatusConfigId = query.containsKey("omsStatusConfigId") ? text(query.get("omsStatusConfigId")) : null
        String omsStatusKeyField = query.containsKey("omsStatusKeyField") ? text(query.get("omsStatusKeyField")) : null
        if (omsStatusConfigId || omsStatusKeyField) {
            if (!omsStatusConfigId || !omsStatusKeyField) {
                throw new IllegalArgumentException("omsStatusConfigId and omsStatusKeyField go together: the OMS to ask and " +
                        "the field that names the order there")
            }
            if (!normalized.any { it.get("recordFieldName") == omsStatusKeyField }) {
                throw new IllegalArgumentException("omsStatusKeyField ${omsStatusKeyField} is not one of the mapped record " +
                        "fields ${normalized.collect { it.get('recordFieldName') }}")
            }
        }
        // DAR-BE-190. With the field naming the HotWax order ITEM as well, each record gets its item's status
        // (omsItemStatusId) instead of the order's: an order stays approved while one line waits, so only the item says
        // whether a shipped line reached HotWax. On SALES_LINES the template's own line key (orderLineId) names it.
        String omsStatusLineKeyField = query.containsKey("omsStatusLineKeyField") ? text(query.get("omsStatusLineKeyField")) : null
        if (omsStatusLineKeyField) {
            if (!omsStatusKeyField) {
                throw new IllegalArgumentException("omsStatusLineKeyField needs omsStatusKeyField: an item is named within its order")
            }
            boolean lineKey = queryTemplate == TEMPLATE_SALES_LINES && omsStatusLineKeyField == "orderLineId"
            if (!lineKey && !normalized.any { it.get("recordFieldName") == omsStatusLineKeyField }) {
                throw new IllegalArgumentException("omsStatusLineKeyField ${omsStatusLineKeyField} is not one of the mapped " +
                        "record fields ${normalized.collect { it.get('recordFieldName') }}" +
                        (queryTemplate == TEMPLATE_SALES_LINES ? " or the line key orderLineId" : ""))
            }
        }

        // DAR-BE-245/329. With the field holding the record's fulfillments by location (LINKED_LOCATIONS), each record (one
        // per order) gets HotWax's shipped shipments counted against them per location (omsShipGroupCheck): one NetSuite
        // fulfillment must not become several HotWax shipments.
        String omsShipGroupsField = query.containsKey("omsShipGroupsField") ? text(query.get("omsShipGroupsField")) : null
        if (omsShipGroupsField) {
            if (!omsStatusKeyField) {
                throw new IllegalArgumentException("omsShipGroupsField needs omsStatusKeyField: shipments are asked of an order")
            }
            if (omsStatusLineKeyField) {
                throw new IllegalArgumentException("omsShipGroupsField counts an order's shipments, so it reads one record per " +
                        "order; omsStatusLineKeyField reads one per line. Set one of them.")
            }
            Map<String, Object> field = normalized.find { it.get("recordFieldName") == omsShipGroupsField }
            if (!field || !LINKED_LOCATIONS.matcher(((String) field.get("sourceColumn")).trim()).matches()) {
                throw new IllegalArgumentException("omsShipGroupsField ${omsShipGroupsField} must be a mapped field read with " +
                        "LINKED_LOCATIONS(ItemShip)")
            }
        }

        // DAR-BE-320. What may move a record of an audit's read by change while no NetSuite stamp does: the HotWax item
        // statuses read off HotWax (omsChangedStatusIds; set, the read by change also reads the orders HotWax's open-order
        // snapshots say changed, DAR-BE-455), and the NetSuite line states read every morning because their HotWax side can
        // move with no change signal at all (liveLineStates; a facility move).
        List<String> omsChangedStatusIds = query.containsKey("omsChangedStatusIds") ? csvList(query.get("omsChangedStatusIds")) : []
        if (omsChangedStatusIds) {
            if (!omsStatusLineKeyField) {
                throw new IllegalArgumentException("omsChangedStatusIds names HotWax item statuses, so it needs omsStatusLineKeyField " +
                        "(each record's item status)")
            }
            omsChangedStatusIds.each {
                if (!(it ==~ /ITEM_[A-Z_]{1,40}/)) throw new IllegalArgumentException("omsChangedStatusIds holds HotWax item statuses (ITEM_...), got: ${it}")
            }
        }
        List<String> liveLineStates = query.containsKey("liveLineStates") ? csvList(query.get("liveLineStates")) : []
        if (liveLineStates) {
            if (queryTemplate != TEMPLATE_SALES_LINES) {
                throw new IllegalArgumentException("liveLineStates names NetSuite line states, so only a ${TEMPLATE_SALES_LINES} query takes it")
            }
            liveLineStates.each {
                if (!LINE_STATES.contains(it)) throw new IllegalArgumentException("liveLineStates holds ${LINE_STATES.join(', ')}, got: ${it}")
            }
        }

        return [
                omsChangedStatusIds   : omsChangedStatusIds,
                liveLineStates        : liveLineStates,
                stageReach            : stageReach,
                waiveRules            : waiveRules,
                matchRules            : matchRules,
                nsSuiteQlSourceQueryId: text(query.get("nsSuiteQlSourceQueryId")),
                recordType            : recordType,
                fromTable             : fromTable,
                dateColumn            : dateColumn,
                fields                : normalized,
                joinKeyFieldName      : joinKeyFieldName,
                joinKeyRowKey         : joinKeyRowKey,
                originFieldName       : originFieldName,
                queryTemplate         : queryTemplate,
                absentChildRecordType : absentChildRecordType,
                presentChildRecordType: presentChildRecordType,
                requireFulfillableOpenLine: requireFulfillableOpenLine,
                requireOverdueShipDate    : requireOverdueShipDate,
                pendingStates             : pendingStates,
                statesExpectingShipment   : statesExpectingShipment,
                statesExpectingInvoice    : statesExpectingInvoice,
                disallowedStates          : disallowedStates,
                requireParentRecordType   : requireParentRecordType,
                amountColumn              : amountColumn,
                minAmount                 : minAmount,
                overdueExcludedShipMethods: overdueExcludedShipMethods,
                lineKeyColumn             : lineKeyColumn,
                usedTransactionTypes      : usedTransactionTypes,
                omsStatusConfigId         : omsStatusConfigId,
                omsStatusKeyField         : omsStatusKeyField,
                omsStatusLineKeyField     : omsStatusLineKeyField,
                omsShipGroupsField        : omsShipGroupsField,
        ] as Map<String, Object>
    }

    /**
     * A bare column is its own row key. An aliased expression comes back under the alias, so that is
     * what mapRowToRecord must read — reading the expression text would find nothing and produce a
     * silently null field.
     */
    private static String impliedAlias(String sourceColumn) {
        def m = sourceColumn =~ /(?i)\s+as\s+([A-Za-z_][A-Za-z0-9_]*)\s*$/
        if (m.find()) return m.group(1)
        return sourceColumn.trim()
    }

    private static void requireIdentifier(String value, String label) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException("${label} must be a plain identifier, got: ${value}")
        }
    }

    private static void requireColumnExpression(String value, String label) {
        requireSafeFragment(value, label)
        if (!COLUMN_EXPRESSION.matcher(value.trim()).matches()) {
            throw new IllegalArgumentException("${label} must be a column or a single aliased function " +
                    "call over columns, got: ${value}")
        }
    }

    /**
     * A statement break or comment start is refused anywhere, quoted or not (so a quote inside a comment is refused with the
     * comment). OC221 (Aditi 2026-11-28): the keyword check reads only the text OUTSIDE quoted string literals, so a value
     * such as 'Drop Ship' is text while DROP outside quotes is still refused; an unterminated literal is refused.
     */
    private static void requireSafeFragment(String value, String label) {
        String raw = value == null ? "" : value
        for (String bad : FORBIDDEN_SEQUENCES) {
            if (raw.contains(bad)) throw new IllegalArgumentException("${label} may not contain '${bad}': ${raw}")
        }
        String outside = outsideQuotedLiterals(raw)
        if (outside == null) {
            throw new IllegalArgumentException("${label} has an unbalanced quote: ${raw}")
        }
        if (FORBIDDEN_KEYWORDS.matcher(outside).matches()) {
            throw new IllegalArgumentException("${label} may not contain a SQL keyword: ${raw}")
        }
    }

    /**
     * The text outside the fragment's single-quoted string literals, each literal read as one space ('' inside a literal is
     * an escaped quote, as SQL reads it); null when a literal is never closed.
     */
    private static String outsideQuotedLiterals(String raw) {
        StringBuilder out = new StringBuilder()
        boolean inLiteral = false
        int i = 0
        while (i < raw.length()) {
            char c = raw.charAt(i)
            if (c == (char) '\'') {
                if (inLiteral && i + 1 < raw.length() && raw.charAt(i + 1) == (char) '\'') {
                    i += 2
                    continue
                }
                inLiteral = !inLiteral
                if (!inLiteral) out.append(' ')
            } else if (!inLiteral) {
                out.append(c)
            }
            i++
        }
        return inLiteral ? null : out.toString()
    }

    /** The SELECT list is exactly the mapped columns — see NsSuiteQlSourceQueryField's description. */
    /** DAR-UI-050. "LINE_SUM(quantitybackordered) AS backordered": a record's lines added up, e.g. its items on backorder. */
    private static final Pattern LINE_SUM = ~/(?i)^LINE_SUM\(\s*([a-z][a-z0-9_]*)\s*\)\s+AS\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * "LINE_ITEMS(quantitybackordered) AS backordered": the record's lines that carry the quantity, each as its SKU and
     * quantity, so a record reads [{sku, quantity}] (mapRowToRecord). LISTAGG fails past 4000 bytes; on gorjana the
     * widest backorder list in a month (Sep 22-Oct 21, 861 orders) was 88.
     */
    private static final Pattern LINE_ITEMS = ~/(?i)^LINE_ITEMS\(\s*([a-z][a-z0-9_]*)\s*\)\s+AS\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * "DEPOSIT_WHEN(SalesOrd, F, 0) AS deposit": T or F, a customer deposit follows the record (link type OrdDep), asked
     * only of that record type in that status at that total (Aditi: Pending Billing at 0); empty on every other record.
     */
    private static final Pattern DEPOSIT_WHEN = ~/^DEPOSIT_WHEN\(\s*([A-Za-z]+)\s*,\s*([A-Z])\s*,\s*([0-9]+)\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-BE-094 R7. "ACCOUNT_USED(42065) AS on_hg_account": T or F, any accounting line of the record posts to the account
     * with that number (gorjana's 42065 Happiness Guarantee). Keyed by the record's own id, so it is cheap: one month of
     * credit memos reads at ~1.4 s a page (2026-10-22), where a lookup by a custom field times out.
     */
    private static final Pattern ACCOUNT_USED = ~/^ACCOUNT_USED\(\s*([0-9]{3,10})\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-BE-149 R21. "ITEM_AMOUNT(34838) AS pos_tax_variance": the record's lines of that item (internal id) added up, e.g.
     * gorjana's POS Tax Variance on a credit memo. "ITEM_AMOUNT(34838 - foreignpaymentamountunused) AS line_after_fix" is
     * that sum less a column of the record, so a rule can ask whether the line covers the memo's open amount. Blank when
     * the record has no line of the item.
     */
    private static final Pattern ITEM_AMOUNT = ~/^ITEM_AMOUNT\(\s*([0-9]{1,10})\s*(?:-\s*([a-z][a-z0-9_]*)\s*)?\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-BE-111. "LINKED(ItemShip) AS shipped", "LINKED(CustInvc, CashSale) AS billed": T or F, a record of any of the
     * types follows the record (link table). A fulfillment counts only once Shipped (STAGE_DONE_STATUS), as on every
     * stage. A flag rather than a filter, so every record is read and an audit finding closes once the record moves on.
     */
    private static final Pattern LINKED = ~/^LINKED\(\s*([A-Za-z]+(?:\s*,\s*[A-Za-z]+)*)\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-UI-080. "LINKED_RECORDS(CustDep) AS deposits": the records of the type that follow the record (link table), each
     * as its number, amount and status in words, so a record reads [{tranId, amount, status}] (mapRowToRecord), e.g. a
     * sales order's customer deposits. "^" parts the fields, as status words hold ":" ("Customer Deposit : Deposited").
     */
    private static final Pattern LINKED_RECORDS = ~/^LINKED_RECORDS\(\s*([A-Za-z]+)\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-UI-081. "LINE_LINKED(ItemShip) AS fulfillments", SALES_LINES only: the numbers of the records of the type that
     * follow THIS line (line link table), e.g. the item fulfillments that shipped it; a record reads [tranId, ...].
     */
    private static final Pattern LINE_LINKED = ~/^LINE_LINKED\(\s*([A-Za-z]+)\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-BE-245. "LINKED_LOCATIONS(ItemShip) AS fulfillments": each record of the type that follows the record (link table),
     * once done (a fulfillment once Shipped, as on every stage), as "location^number" where location is the internal id
     * of the location its lines ship from (the largest, should one span two); a record reads ["77^IF387146", ...]. HotWax names the same place by its
     * facility's externalId, so a sales order's fulfillments can be counted against HotWax's shipments per location (DAR-BE-329).
     */
    static final Pattern LINKED_LOCATIONS = ~/^LINKED_LOCATIONS\(\s*([A-Za-z]+)\s*\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    /**
     * DAR-BE-453. "ADDRESSEE(billingaddress, shippingaddress) AS customer_name": the name on the record's own address, the
     * first of those named that has one, never the address itself. A Shopify order's NetSuite customer is often one
     * placeholder (Malbon: "1 Shopify Customer" on every order), so the person is the order's addressee. One sub-select
     * over the record joining its addresses: NetSuite refuses a function over two sub-selects (2026-12-03, 400).
     */
    private static final Pattern ADDRESSEE = ~/^ADDRESSEE\(\s*(billingaddress|shippingaddress)\s*(?:,\s*(billingaddress|shippingaddress)\s*)?\)\s+(?i:AS)\s+([A-Za-z_][A-Za-z0-9_]*)$/
    private static final Pattern ADDRESSEE_ANY = ~/(?i)^ADDRESSEE\s*\(.*/
    private static final Map<String, List<String>> ADDRESS_TABLES = [
            billingaddress : ["transactionBillingAddress", "adb"],
            shippingaddress: ["transactionShippingAddress", "ads"],
    ]
    private static final String LINE_LINK_TABLE = "nexttransactionlinelink"

    /** A SALES_LINES header column that is a sub-select over the line's order: every line of the order reads the same value. */
    private static boolean orderSubSelect(String col) {
        return LINKED_RECORDS.matcher(col).matches() || LINE_SUM.matcher(col).matches() || LINE_ITEMS.matcher(col).matches()
                || ADDRESSEE.matcher(col).matches()
    }

    /**
     * The SELECT list. A LINE_SUM or LINE_ITEMS column becomes a sub-select over the record's item lines, DEPOSIT_WHEN
     * one over its links; outer names the record as the query does: "t" where it is aliased, "transaction" in the
     * RECORDS query, which carries no alias.
     */
    static List<String> selectColumns(Map<String, Object> spec, String outer = "t") {
        return ((List<Map<String, Object>>) spec.get("fields")).collect { Map<String, Object> f ->
            String col = ((String) f.get("sourceColumn")).trim()
            def m = LINE_SUM.matcher(col)
            if (m.matches()) {
                return "(SELECT SUM(bl.${m.group(1)}) FROM transactionline bl WHERE bl.transaction = ${outer}.id AND bl.mainline = 'F') AS ${m.group(2)}".toString()
            }
            m = LINE_ITEMS.matcher(col)
            if (m.matches()) {
                return ("(SELECT LISTAGG(bi.itemid || ':' || TO_CHAR(bl.${m.group(1)}), '|') WITHIN GROUP (ORDER BY bl.id) " +
                        "FROM transactionline bl JOIN item bi ON bi.id = bl.item WHERE bl.transaction = ${outer}.id " +
                        "AND bl.mainline = 'F' AND bl.${m.group(1)} <> 0) AS ${m.group(2)}").toString()
            }
            m = ACCOUNT_USED.matcher(col)
            if (m.matches()) {
                return ("CASE WHEN EXISTS (SELECT 1 FROM transactionaccountingline au JOIN account aa ON aa.id = au.account " +
                        "WHERE au.transaction = ${outer}.id AND aa.acctnumber = '${m.group(1)}') THEN 'T' ELSE 'F' END AS ${m.group(2)}").toString()
            }
            m = ITEM_AMOUNT.matcher(col)
            if (m.matches()) {
                String sum = "(SELECT SUM(ia.foreignamount) FROM transactionline ia WHERE ia.transaction = ${outer}.id " +
                        "AND ia.item = ${m.group(1)} AND ia.mainline = 'F')"
                return "${m.group(2) ? "${sum} - ${outer}.${m.group(2)}" : sum} AS ${m.group(3)}".toString()
            }
            m = LINKED.matcher(col)
            if (m.matches()) {
                String alias = m.group(2), lk = "lk_${alias}", lc = "lc_${alias}"
                String types = m.group(1).split(/\s*,\s*/).collect { String type -> "(${lc}.type = '${type}'${stageDone(lc, type)})" }.join(" OR ")
                return ("CASE WHEN EXISTS (SELECT 1 FROM ${LINK_TABLE} ${lk} JOIN transaction ${lc} ON ${lc}.id = ${lk}.nextdoc " +
                        "WHERE ${lk}.previousdoc = ${outer}.id AND (${types})) THEN 'T' ELSE 'F' END AS ${alias}").toString()
            }
            m = LINKED_LOCATIONS.matcher(col)
            if (m.matches()) {
                // One entry per record: its location comes from a sub-select, not a join to its lines, because SuiteQL
                // ignores DISTINCT inside LISTAGG (RAILS 2026-11-12: one fulfillment came back once per line, 60 times).
                String alias = m.group(2), lk = "lk_${alias}", lr = "lr_${alias}", ll = "ll_${alias}"
                String entry = "TO_CHAR((SELECT MAX(${ll}.location) FROM transactionline ${ll} WHERE ${ll}.transaction = ${lr}.id " +
                        "AND ${ll}.mainline = 'F')) || '^' || ${lr}.tranid"
                return ("(SELECT LISTAGG(${entry}, '|') WITHIN GROUP (ORDER BY ${lr}.id) FROM ${LINK_TABLE} ${lk} " +
                        "JOIN transaction ${lr} ON ${lr}.id = ${lk}.nextdoc WHERE ${lk}.previousdoc = ${outer}.id " +
                        "AND ${lr}.type = '${m.group(1)}'${stageDone(lr, m.group(1))}) AS ${alias}").toString()
            }
            m = LINKED_RECORDS.matcher(col)
            if (m.matches()) {
                String alias = m.group(2), lk = "lk_${alias}", lr = "lr_${alias}"
                return ("(SELECT LISTAGG(${lr}.tranid || '^' || TO_CHAR(${lr}.foreigntotal) || '^' || BUILTIN.DF(${lr}.status), '|') " +
                        "WITHIN GROUP (ORDER BY ${lr}.id) FROM ${LINK_TABLE} ${lk} JOIN transaction ${lr} ON ${lr}.id = ${lk}.nextdoc " +
                        "WHERE ${lk}.previousdoc = ${outer}.id AND ${lr}.type = '${m.group(1)}') AS ${alias}").toString()
            }
            m = ADDRESSEE.matcher(col)
            if (m.matches()) {
                String alias = m.group(3), rec = "adx_${alias}"
                List<String> named = [m.group(1), m.group(2)].findAll { it }.unique()
                List<String> names = named.collect { String field -> "${ADDRESS_TABLES[field][1]}_${alias}.addressee".toString() }
                String joins = named.collect { String field ->
                    String a = "${ADDRESS_TABLES[field][1]}_${alias}"
                    "LEFT JOIN ${ADDRESS_TABLES[field][0]} ${a} ON ${a}.nkey = ${rec}.${field}"
                }.join(" ")
                String name = names.size() == 1 ? names[0] : "COALESCE(${names.join(', ')})"
                return "(SELECT ${name} FROM transaction ${rec} ${joins} WHERE ${rec}.id = ${outer}.id) AS ${alias}".toString()
            }
            m = DEPOSIT_WHEN.matcher(col)
            if (m.matches()) {
                return ("CASE WHEN ${outer}.type = '${m.group(1)}' AND ${outer}.status = '${m.group(2)}' AND ${outer}.foreigntotal = ${m.group(3)} " +
                        "THEN CASE WHEN EXISTS (SELECT 1 FROM nexttransactionlink dk JOIN transaction dd ON dd.id = dk.nextdoc " +
                        "WHERE dk.previousdoc = ${outer}.id AND dd.type = 'CustDep') THEN 'T' ELSE 'F' END END AS ${m.group(4)}").toString()
            }
            return col
        }
    }

    /** A LINKED_RECORDS value, "number^amount^status|...", as [{tranId, amount, status}]; TO_CHAR's ".83" reads 0.83. */
    static List<Map<String, String>> linkedRecords(Object value) {
        String listed = text(value)
        if (!listed) return []
        return listed.split(/\|/).collect { String entry ->
            List<String> parts = entry.split(/\^/, 3).toList()
            String amount = text(parts.size() > 1 ? parts[1] : null)
            // OC242: one darpan's BoundedDecimal cannot bound (1E999999999, NaN) stays as written, never written out in full
            BigDecimal number = BoundedDecimal.exact(amount)
            if (number != null) amount = number.toPlainString()
            [tranId: text(parts[0]), amount: amount, status: text(parts.size() > 2 ? parts[2] : null)] as Map<String, String>
        }
    }

    /** A LINE_ITEMS value, "SKU:qty|SKU:qty", as [{sku, quantity}]; split at the last ':' so a SKU may hold one. */
    static List<Map<String, String>> lineItems(Object value) {
        String listed = text(value)
        if (!listed) return []
        return listed.split(/\|/).collect { String entry ->
            int at = entry.lastIndexOf(':')
            [sku: text(at < 0 ? entry : entry.substring(0, at)), quantity: at < 0 ? null : text(entry.substring(at + 1))] as Map<String, String>
        }
    }

    /**
     * Half-open [from, to) on the configured date column, matching the OMS connector's
     * orderDateFrom/orderDateThru so consecutive windows cannot double-count a record sitting exactly
     * on the boundary. SuiteQL's BETWEEN is inclusive at both ends and is deliberately not used.
     *
     * NOTE trandate is DATE-granular and expressed in the NetSuite account's timezone, so windows
     * should be day-aligned; a sub-day window will not narrow the result.
     *
     * ORDER BY id is the page key: eachPage asks for the rows after the last id read (keyset paging, OC109), so it must be
     * a total order. It stays hardcoded on purpose: `id` is the internal key on every SuiteQL table, and letting a config
     * choose a non-unique sort would let a page boundary fall inside a run of equal keys.
     */
    static String buildRecordsQuery(Map<String, Object> spec, String fromDate, String toDate, String asOfDate = null) {
        String template = (String) (spec.get("queryTemplate") ?: TEMPLATE_RECORDS)
        // DAR-BE-318: a kept-copy read of a template that cannot be kept is refused however its spec was marked
        if (spec.get("stamped") || spec.get("changedSince")) {
            String problem = keptCopyProblem(spec)
            if (problem) throw new IllegalArgumentException(problem)
        }
        // DAR-BE-320: so is an audit's read by change of a query that cannot be read so
        if (spec.get("changedFrom")) {
            String problem = changedReadProblem(spec)
            if (problem) throw new IllegalArgumentException("${CHANGED_READ_REFUSED}: ${problem}".toString())
        }
        if (template == TEMPLATE_ACTIVE_ITEMS) return buildActiveItemsQuery(spec, asOfDate)
        if (!spec.get("lookupKeys")) {
            requireIsoDate(fromDate, "fromDate")
            // a read by what changed has no upper bound (ruling 3b1-6)
            if (!spec.get("changedSince")) requireIsoDate(toDate, "toDate")
        }
        String dateColumn = (String) spec.get("dateColumn")

        // RECORDS stays BYTE-IDENTICAL to what shipped for DAR-BE-032/044, alias and all (there is
        // none). Every stored row predates the template field, so a default that even reformatted this
        // query would change an extract already proven against gorjana production. Only a dataset read
        // (stamped) adds its two stamp columns.
        if (template == TEMPLATE_RECORDS) {
            return "SELECT ${selectColumns(spec, (String) spec.get('fromTable')).join(', ')}" +
                    "${stampColumns(spec, (String) spec.get('fromTable'), null)} FROM ${spec.get('fromTable')} " +
                    "WHERE type = '${spec.get('recordType')}' " +
                    population(spec, dateColumn, fromDate, toDate, null) +
                    "ORDER BY id"
        }

        if (template == TEMPLATE_STATE_CONTRADICTION) {
            return buildStateContradictionQuery(spec, fromDate, toDate, asOfDate, dateColumn)
        }

        if (template == TEMPLATE_SALES_LINES) {
            return buildSalesLinesQuery(spec, fromDate, toDate, dateColumn)
        }

        StringBuilder sql = new StringBuilder()
        sql << "SELECT ${selectColumns(spec).join(', ')} FROM ${spec.get('fromTable')} t "
        sql << "WHERE t.type = '${spec.get('recordType')}' "
        sql << population(spec, dateColumn, fromDate, toDate, "t")
        String waived = waivePredicate(spec)
        if (template == TEMPLATE_RECORDS_MATCHING) {
            sql << "AND ${matchPredicate(spec)} ORDER BY t.id"
            return sql.toString()
        }
        if (template == TEMPLATE_LINKED_CHILD_PRESENT_ABSENT || template == TEMPLATE_LINKED_CHILD_PRESENT) {
            String has = linkedChildPredicate(true, (String) spec.get('presentChildRecordType'), '', spec)
            sql << (waived && template == TEMPLATE_LINKED_CHILD_PRESENT ? "AND (${has} OR ${waived}) " : "AND ${has} ")
        }
        if (template != TEMPLATE_LINKED_CHILD_PRESENT) {
            String has = linkedChildPredicate(false, (String) spec.get('absentChildRecordType'), template == TEMPLATE_LINKED_CHILD_PRESENT_ABSENT ? '2' : '', spec)
            if (template == TEMPLATE_LINKED_CHILD_EXCUSED) {
                sql << "AND NOT ${has} AND ${waived ? "(${waived})" : '1 = 0'} "
            } else {
                sql << (waived && template == TEMPLATE_LINKED_CHILD_ABSENT ? "AND NOT (${has} OR ${waived}) " : "AND NOT ${has} ")
            }
        }
        if (spec.get("requireFulfillableOpenLine")) sql << "AND ${FULFILLABLE_OPEN_LINE_PREDICATE} "
        if (spec.get("requireOverdueShipDate")) {
            if (!asOfDate) {
                throw new IllegalArgumentException("requireOverdueShipDate needs an asOfDate: the gate " +
                        "compares shipdate against the day the run is taken, and omitting it would " +
                        "silently drop the gate rather than fail")
            }
            requireIsoDate(asOfDate, "asOfDate")
            sql << "AND t.shipdate IS NOT NULL AND t.shipdate < TO_DATE('${asOfDate}', 'YYYY-MM-DD') "
        }
        sql << "ORDER BY t.id"
        return sql.toString()
    }

    /**
     * "Is there ANY link from this parent to a child of this type."
     *
     * NO LINKTYPE FILTER, deliberately: a stage is reachable by SEVERAL linktypes — gorjana's
     * fulfillments arrive as both ShipRcpt and KitShip — so pinning one silently drops 48 kit shipments
     * a day. And the subquery is NOT windowed: the child transaction is dated later than its parent
     * (fulfillment p99 4 days, invoice p99 36), so bounding it would report every order near the end of
     * the window as having no child, which is the false positive this feature exists to avoid.
     */
    /**
     * Does the order's status agree with its chain?
     *
     * <p>Three branches, each a different disagreement, OR-ed together. A status named in no list is
     * not reported at all — that is how H (closed with neither child 39 times in 55, i.e. cancelled)
     * stays out without needing an exclusion rule.
     *
     * <p>Only the pending branch is time-sensitive. An order at a post-billing status with no
     * fulfillment is wrong today; an order still pending is wrong only once it passes the date
     * NetSuite itself promised.
     */
    private static String buildStateContradictionQuery(Map<String, Object> spec, String fromDate,
                                                       String toDate, String asOfDate, String dateColumn) {
        List<String> pending = (List<String>) spec.get("pendingStates")
        List<String> expectShipment = (List<String>) spec.get("statesExpectingShipment")
        List<String> expectInvoice = (List<String>) spec.get("statesExpectingInvoice")
        // Wrong on its own terms rather than in disagreement with the chain: "nothing should sit in
        // Pending Billing" holds whether or not an invoice exists, so this is the one expectation
        // here that needs no chain lookup at all.
        List<String> disallowed = (List<String>) spec.get("disallowedStates")
        String noShipment = "NOT " + linkedChildPredicate(false, "ItemShip", "")
        String noInvoice = "NOT " + linkedChildPredicate(false, "CustInvc", "2")

        if (pending && !asOfDate) {
            throw new IllegalArgumentException("pendingStates needs an asOfDate: those rows are a " +
                    "finding only once past the promised ship date, and omitting it would report every " +
                    "pending order in the window")
        }
        if (asOfDate) requireIsoDate(asOfDate, "asOfDate")

        // Collected-in-store orders have no ship deadline to miss. A NOT EXISTS rather than a join so
        // the FROM stays single-table like every other predicate here. Pending branch ONLY: a picked-up
        // order is still fulfilled and still invoiced, and excluding it from those would hide real
        // failures behind a delivery choice.
        List<String> excludedMethods = (List<String>) spec.get("overdueExcludedShipMethods")
        String notCollected = excludedMethods
                ? " AND NOT EXISTS (SELECT 1 FROM shipitem sm WHERE sm.id = t.shipmethod " +
                  "AND sm.itemid IN ${inList(excludedMethods)})"
                : ""

        // The shipment branch alone carries the line gate. An order with nothing shippable on it was
        // never going to have a fulfillment — measured: every "billed, not shipped" finding on
        // 2026-08-01 was a gift-card order, and NetSuite's own fulfillable flag already separates
        // them (6803 of 6856 status-G orders had an open fulfillable line; the 53 that did not were
        // exactly those findings). Reading the flag beats naming the SKU: it generalises to every
        // unshippable item and does not rot when the item id changes.
        String shippableLine = spec.get("requireFulfillableOpenLine") ? " AND ${FULFILLABLE_OPEN_LINE_PREDICATE}" : ""

        // Condition, code and wording travel together so a branch cannot reach the WHERE without a
        // matching label. They were three parallel lists before, which is how the first cut of this
        // template shipped a CASE whose ELSE claimed NOT_INVOICED for rows that had reached the
        // result some other way.
        //
        // Wording is deliberately generic across each status list — "billed, never shipped" reads
        // better but is only true for D and G, and would be a lie on E and F. It has to stay generic
        // across RECORD TYPES too: this template ran only on sales orders until NS_INVOICE_OPEN, and
        // the STATUS_NOT_ALLOWED brief said "Order is in a status ..." on a CustInvc for exactly one
        // live run. Name no noun the config can contradict. The brief is written
        // by the QUERY rather than composed in the UI, so it is frozen into the run document: a
        // result re-opened in six months says what it said the day it ran.
        List<List<String>> findings = []
        if (pending) {
            findings.add([("t.status IN ${inList(pending)} AND t.shipdate IS NOT NULL " +
                    "AND t.shipdate < TO_DATE('${asOfDate}', 'YYYY-MM-DD') AND ${noShipment}" +
                    "${notCollected}").toString(),
                          "OVERDUE_NOT_SHIPPED", "Past its ship date, not shipped"])
        }
        if (expectShipment) {
            findings.add(["t.status IN ${inList(expectShipment)} AND ${noShipment}${shippableLine}".toString(),
                          "NOT_SHIPPED", "Status expects a shipment; none recorded"])
        }
        if (expectInvoice) {
            findings.add(["t.status IN ${inList(expectInvoice)} AND ${noInvoice}".toString(),
                          "NOT_INVOICED", "Status expects an invoice; none recorded"])
        }
        // Last, so that where it overlaps a chain expectation the more specific reason wins the
        // label: "billed but never shipped" tells an operator what to go fix, where "should not be
        // in this status" only tells them where it is sitting.
        if (disallowed) {
            findings.add(["t.status IN ${inList(disallowed)}".toString(),
                          "STATUS_NOT_ALLOWED", "In a status it should never rest in"])
        }

        List<String> branches = findings.collect { "(${it[0]})".toString() }

        // Codes are code-owned, not configurable: a finding that does not say WHICH contradiction it
        // is leaves the operator to re-derive it from the status, and the config layer cannot express
        // a CASE anyway (COLUMN_EXPRESSION allows a column or one aliased function call).
        //
        // A single-branch query needs no CASE at all — and must not emit one, since `CASE ELSE x END`
        // is not SQL. Otherwise every branch but the last is a WHEN and the last is the ELSE, which
        // keeps the generated SQL the same shape it had before disallowedStates existed.
        String contradiction = caseOver(findings, 1)
        String briefColumn = caseOver(findings, 2)

        StringBuilder sql = new StringBuilder()
        sql << "SELECT ${selectColumns(spec).join(', ')}, ${contradiction} AS contradiction, " +
                "${briefColumn} AS contradiction_brief "
        sql << "FROM ${spec.get('fromTable')} t "
        sql << "WHERE t.type = '${spec.get('recordType')}' "
        sql << population(spec, dateColumn, fromDate, toDate, "t")
        String parentType = (String) spec.get("requireParentRecordType")
        if (parentType) sql << "AND ${linkedParentPredicate(parentType)} "
        // IS NOT NULL is redundant against SQL's three-valued logic — `NULL >= 1` is unknown and
        // already drops the row — but written out so which way the gate falls is readable without
        // knowing that. gorjana has no null balances today, so the behaviour is otherwise untested.
        String amountCol = (String) spec.get("amountColumn")
        if (amountCol) {
            sql << "AND t.${amountCol} IS NOT NULL AND t.${amountCol} >= ${spec.get('minAmount')} "
        }
        sql << "AND (${branches.join(' OR ')}) "
        sql << "ORDER BY t.id"
        return sql.toString()
    }

    /**
     * One state per line, so a run can include exactly one with a single INCLUDE_IN rule. The order is the
     * meaning: billed wins over closed (a line billed and then closed was done), and closed wins over
     * shipped. On gorjana every closed unbilled line was unshipped and 424 of 427 sat on Closed (H)
     * orders (SalesOrd 2026-10-01..08), so CLOSED is NetSuite's cancel, not a second kind of done.
     * Quantities are signed on sales order lines, hence <> 0 rather than > 0.
     */
    /** DAR-BE-320. The line states LINE_STATE_CASE answers. */
    static final List<String> LINE_STATES = ["OPEN", "SHIPPED", "CLOSED", "BILLED"].asImmutable()

    private static final String LINE_STATE_CASE = "CASE WHEN tl.quantitybilled <> 0 THEN 'BILLED' " +
            "WHEN tl.isclosed = 'T' THEN 'CLOSED' WHEN tl.quantityshiprecv <> 0 THEN 'SHIPPED' ELSE 'OPEN' END"

    /**
     * One row per keyed line. Header columns are aliased back to their own names so the
     * rows come back keyed exactly as mapRowToRecord reads them; the line columns take the aliases
     * TEMPLATE_RECORD_COLUMNS maps.
     *
     * ORDER BY t.id, tl.id: t.id alone is no longer a total order once a header fans out into lines, so the page key is the
     * pair (eachPage asks for the rows after (order, line), an order's lines may fall either side of a page break).
     */
    private static String buildSalesLinesQuery(Map<String, Object> spec, String fromDate, String toDate,
                                               String dateColumn) {
        String lineKey = (String) spec.get("lineKeyColumn")
        List<String> header = ((List<Map<String, Object>>) spec.get("fields")).collect { Map<String, Object> f ->
            String col = ((String) f.get('sourceColumn')).trim()
            def lineLinked = LINE_LINKED.matcher(col)
            if (lineLinked.matches()) {
                String alias = lineLinked.group(2), ll = "ll_${alias}", lr = "lr_${alias}"
                return ("(SELECT LISTAGG(${lr}.tranid, '|') WITHIN GROUP (ORDER BY ${lr}.id) FROM ${LINE_LINK_TABLE} ${ll} " +
                        "JOIN transaction ${lr} ON ${lr}.id = ${ll}.nextdoc WHERE ${ll}.previousdoc = t.id AND ${ll}.previousline = tl.id " +
                        "AND ${lr}.type = '${lineLinked.group(1)}') AS ${alias}").toString()
            }
            orderSubSelect(col) ? selectColumns([fields: [f]] as Map<String, Object>, "t")[0] :
                    "t.${col} AS ${f.get('rowKey')}".toString()
        }
        String joinKeyColumn = ((List<Map<String, Object>>) spec.get("fields"))
                .find { it.get("recordFieldName") == spec.get("joinKeyFieldName") }
                .get("sourceColumn").toString().trim()

        StringBuilder sql = new StringBuilder()
        sql << "SELECT ${header.join(', ')}, tl.${lineKey} AS order_line_id, " +
                "tl.quantityshiprecv AS quantity_shipped, tl.quantitybackordered AS quantity_backordered, " +
                "tl.isclosed AS line_closed, tl.id AS line_id, tl.itemtype AS item_type, " +
                "tl.quantitybilled AS quantity_billed, ${LINE_STATE_CASE} AS line_state, " +
                // DAR-BE-093 (gorjana R3, "every store sale carries its store"): the line's location, so a conclusion can
                // name a completed item NetSuite cannot ship because its line has no location.
                "tl.location AS line_location, " +
                // DAR-UI-099: the item and amount, so a line with no HotWax line id (a store-credit payment) can be named.
                "BUILTIN.DF(tl.item) AS item_name, (-1 * tl.netamount) AS line_amount" +
                // DAR-BE-318: a dataset read's two stamp columns, the order's (every line of it carries the same stamp)
                stampColumns(spec, "t", "t") + " "
        sql << "FROM ${spec.get('fromTable')} t JOIN transactionline tl ON tl.transaction = t.id "
        sql << "WHERE t.type = '${spec.get('recordType')}' "
        sql << population(spec, dateColumn, fromDate, toDate, "t")
        sql << "AND tl.mainline = 'F' "
        // DAR-UI-099 (Aditi: "in the case of store credit, a store credit line item is added"): NetSuite's payment lines
        // ("Store Credit - Redemption") carry no HotWax line id. They are read so an order shows every line, written with
        // nsUnkeyedLine "Y", and set aside by the connector's declared Keep line in Spark: never compared, never a finding.
        // DAR-BE-318 (plan 3b-2b, Task 20): this clause stays a read-side limit, not Keep. It never read the other unkeyed
        // lines, so nothing was set aside for them; reading them only to set them aside would grow the side file.
        sql << "AND (tl.${lineKey} IS NOT NULL OR tl.itemtype = '${UNKEYED_LINE_ITEM_TYPE}') AND t.${joinKeyColumn} IS NOT NULL "
        sql << "ORDER BY t.id, tl.id"
        return sql.toString()
    }

    /**
     * Renders one of the parallel label columns: the value at {@code slot} in each finding triple,
     * keyed by that finding's condition. Every branch but the last becomes a WHEN and the last
     * becomes the ELSE, so a row in the result always leaves with a reason.
     */
    private static String caseOver(List<List<String>> findings, int slot) {
        if (findings.size() == 1) return "'${findings[0][slot]}'".toString()
        List<String> whens = findings[0..-2].collect { "WHEN ${it[0]} THEN '${it[slot]}'".toString() }
        return "CASE ${whens.join(' ')} ELSE '${findings[-1][slot]}' END".toString()
    }

    /**
     * Shipping method NAMES, which carry spaces ("Store Pickup") and so cannot use the identifier
     * check the status codes use. Still a whitelist rather than escaping: these are interpolated into
     * SuiteQL text, and a quote or semicolon is refused outright.
     */
    private static List<String> parseShipMethodList(Object raw, String label) {
        String value = text(raw)
        if (!value) return []
        return value.split(",").collect { it.trim() }.findAll { it }.collect { String name ->
            if (!(name ==~ /[A-Za-z0-9][A-Za-z0-9 _\-]{0,40}/)) {
                throw new IllegalArgumentException("${label} must be comma-separated shipping method " +
                        "names (letters, digits, spaces, dashes), got: ${name}")
            }
            return name
        }
    }

    /** Plain NetSuite status codes only: letters and digits, comma separated. */
    private static List<String> parseStatusList(Object raw, String label) {
        String value = text(raw)
        if (!value) return []
        return value.split(",").collect { it.trim() }.findAll { it }.collect { String code ->
            if (!(code ==~ /[A-Za-z0-9]{1,8}/)) {
                throw new IllegalArgumentException("${label} must be comma-separated status codes, got: ${code}")
            }
            return code.toUpperCase()
        }
    }

    /** DAR-BE-320. A comma list, trimmed, upper-cased, each once; its values are checked by the caller. */
    private static List<String> csvList(Object raw) {
        String value = text(raw)
        if (!value) return []
        return value.split(",").collect { it.trim().toUpperCase() }.findAll { it }.unique() as List<String>
    }

    private static String inList(List<String> codes) {
        return "(" + codes.collect { "'${it}'" }.join(",") + ")"
    }

    /**
     * The link read backwards: nextdoc is the record under test, previousdoc is what produced it.
     * Alias suffix 0 because l/c and l2/c2 are already taken by the child predicates, and a silent
     * alias collision inside a correlated subquery changes which row it tests.
     */
    private static String linkedParentPredicate(String parentRecordType) {
        return "EXISTS (SELECT 1 FROM ${LINK_TABLE} l0 " +
                "JOIN transaction p ON p.id = l0.previousdoc " +
                "WHERE l0.nextdoc = t.id AND p.type = '${parentRecordType}')"
    }

    /** DAR-UI-050. The stage exception that names items (by SKU) rather than a field of the record. */
    static final String WAIVE_ITEM = "item"
    /** Item types NetSuite fulfills: an order holding one of these, other than the named items, still has something to ship. */
    static final List<String> SHIPPED_ITEM_TYPES = ["InvtPart", "Kit", "Assembly"].asImmutable()

    /**
     * DAR-UI-050. "The stage is waived for this record": a custbody field is compared as the text it holds, a standard
     * list field (shipmethod) by its display name, which is what a person picked from the dropdown.
     *
     * Items are line-level, so the record is waived when it holds a named item and nothing else that ships: a gift
     * card ordered with a necklace that never shipped is still owed its fulfillment. (gorjana Oct 12-14: 110 of 132
     * billed-never-shipped orders held GFT-CP, and every one of them held nothing that ships.)
     */
    private static String waivePredicate(Map<String, Object> spec) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) spec.get("waiveRules")
        if (!rules) return null
        return rules.collect { Map<String, Object> r -> waiveRulePredicate((String) r.get("fieldId"), (List<String>) r.get("values")) }.join(" OR ")
    }

    private static String waiveRulePredicate(String field, List<String> values) {
        String named = values.collect { "'${it}'" }.join(', ')
        if (field == WAIVE_ITEM) {
            return "(EXISTS (SELECT 1 FROM transactionline wl JOIN item wi ON wi.id = wl.item " +
                    "WHERE wl.transaction = t.id AND wi.itemid IN (${named})) " +
                    "AND NOT EXISTS (SELECT 1 FROM transactionline wo JOIN item woi ON woi.id = wo.item " +
                    "WHERE wo.transaction = t.id AND wo.mainline = 'F' " +
                    "AND woi.itemtype IN (${SHIPPED_ITEM_TYPES.collect { "'${it}'" }.join(', ')}) AND woi.itemid NOT IN (${named})))"
        }
        String column = field.startsWith("custbody") ? "t.${field}" : "BUILTIN.DF(t.${field})"
        // DAR-OPS-029 S41a (OC138): two-valued, never NULL. "column IN (...)" is NULL on an empty field, and inside
        // NOT (has OR waived) that dropped a record with no stage and no exception value from every place (missing, past,
        // excused), where the snapshot found it missing. An empty field does not excuse, on both paths.
        return "(${column} IS NOT NULL AND ${column} IN (${named}))"
    }

    private static String linkedChildPredicate(boolean present, String childRecordType, String suffix, Map<String, Object> spec = null) {
        String link = "l${suffix}", child = "c${suffix}"
        Map reach = (Map) ((Map) spec?.get("stageReach"))?.get(childRecordType)
        // DAR-UI-052. A stage reached by any of several records: one OR of their predicates, each with its own aliases.
        if (reach?.get("anyOf")) {
            List<Map> alternatives = (List<Map>) reach.get("anyOf")
            List<String> ors = []
            for (int i = 0; i < alternatives.size(); i++) {
                Map alt = alternatives[i]
                String own = "${suffix}_${i}".toString(), type = (String) alt.get("recordType")
                Map via = (Map) alt.get("via")
                if (via) {
                    ors << ("EXISTS (SELECT 1 FROM transaction v${own} JOIN transaction c${own} ON c${own}.${alt.get('stageField')} = TO_CHAR(v${own}.id) " +
                            "WHERE v${own}.type = '${via.get('recordType')}' AND v${own}.${via.get('stageField')} = t.${via.get('startField')} " +
                            "AND c${own}.type = '${type}'${stageDone("c${own}", type)})").toString()
                } else {
                    Map<String, Object> ownSpec = alt.get("startField") ? [stageReach: (Object) [(type): [startField: alt.get("startField"), stageField: alt.get("stageField")]]] as Map<String, Object> : null
                    ors << linkedChildPredicate(present, type, own, ownSpec)
                }
            }
            return "(" + ors.join(" OR ") + ")"
        }
        // DAR-BE-073. A stage reached by a shared field: a record of the child type carrying the start record's value.
        if (reach) {
            return "EXISTS (SELECT 1 FROM transaction ${child} WHERE ${child}.type = '${childRecordType}' " +
                    "AND ${child}.${reach.stageField} = t.${reach.startField}${stageDone(child, childRecordType)})"
        }
        return "EXISTS (SELECT 1 FROM ${LINK_TABLE} ${link} " +
                "JOIN transaction ${child} ON ${child}.id = ${link}.nextdoc " +
                "WHERE ${link}.previousdoc = t.id AND ${child}.type = '${childRecordType}'${stageDone(child, childRecordType)})"
    }

    /**
     * DAR-UI-050 bug. The status a child must carry to count as reaching its stage, where existing is not enough. A
     * fulfillment is made at the pick, so a Picked (A) or Packed (B) one sits on a Pending Fulfillment order (gorjana
     * Oct 12-21: all 17, linktype PickPack; a RAILS one read "Shipped, never billed"). Only Shipped (C) has shipped.
     */
    private static final Map<String, String> STAGE_DONE_STATUS = [ItemShip: "C"].asImmutable()

    private static String stageDone(String child, String childRecordType) {
        String status = STAGE_DONE_STATUS.get(childRecordType)
        return status ? " AND ${child}.status = '${status}'" : ""
    }

    /**
     * THE TRIAGE GATE, and it is the difference between 97 findings and 5 (measured, gorjana 2026-09-17).
     * An order with no fulfillment is not a defect if no line was ever fulfillable — service and
     * non-inventory orders can never have one — or if its lines were deliberately closed. Both are read
     * from the line, which is why this cannot be a Keep rule over the extract: a rule can only
     * match a field the extractor already emitted.
     */
    /**
     * THE OVERDUE GATE. "Has no fulfillment" and "is late" are the same question only at distance: run
     * over a day eight weeks back the answer was 4, run over YESTERDAY it was 1042 — every one status
     * B, a whole day's order book that simply had not shipped yet. Measured lag is p50 0 / p95 2 /
     * max 15 days, so any recent window is mostly pipeline.
     *
     * shipdate is the date NetSuite itself committed to, which beats trandate-plus-a-guessed-lag: it
     * is the business's own promise rather than our estimate of one. A null shipdate is NOT overdue —
     * an order nobody promised a date for cannot be late.
     */
    private static final String FULFILLABLE_OPEN_LINE_PREDICATE =
            "EXISTS (SELECT 1 FROM transactionline tl WHERE tl.transaction = t.id " +
                    "AND tl.fulfillable = 'T' AND tl.isclosed = 'F')"

    /**
     * The dates are interpolated into SuiteQL text, so the format is enforced rather than escaped —
     * anything that is not exactly yyyy-MM-dd is refused before it can reach the query.
     */
    private static void requireIsoDate(String value, String label) {
        if (!(value ==~ /\d{4}-\d{2}-\d{2}/)) {
            throw new IllegalArgumentException("${label} must be yyyy-MM-dd, got: ${value}")
        }
    }

    /**
     * Projects one SuiteQL row onto the reconciliation record shape named by the spec.
     *
     * For the OMS order-presence pair the join key is custbody_hc_order_id — the field the HotWax
     * integration itself writes, so a match means "this NetSuite order came from that OMS order"
     * rather than "these two strings happen to be equal", which is all otherrefnum could ever mean.
     *
     * A row with no join-key value keeps a null there rather than being dropped: those are records
     * keyed in directly in NetSuite, and hiding them here would make the difference count
     * unexplainable. They are set aside by a Keep rule in Spark (the tenant's, DAR-BE-318), so the
     * exclusion is the operator's decision and shows up in the run's Keep summary.
     */
    /**
     * Row key -> record field for columns a template contributes itself. They are not in
     * NsSuiteQlSourceQueryField because an operator does not choose them: the template emits them or
     * it does not, and a projection that could omit them would let a run report findings with no
     * stated reason.
     */
    private static final Map<String, String> TEMPLATE_RECORD_COLUMNS = [
            contradiction      : "contradiction",
            contradiction_brief: "contradictionBrief",
            // SALES_LINES. Mapped only when present in the row, so no other template gains a field.
            order_line_id       : "orderLineId",
            quantity_shipped    : "quantityShipped",
            quantity_backordered: "quantityBackordered",
            line_closed         : "lineClosed",
            line_id             : "lineId",
            item_type           : "itemType",
            quantity_billed     : "quantityBilled",
            line_state          : "lineState",
            line_location       : "lineLocation",
            item_name           : "itemName",
            line_amount         : "lineAmount",
    ].asImmutable()

    /** DAR-UI-099: the one kind of SALES_LINES line read with no HotWax line id, for context only. */
    static final String UNKEYED_LINE_ITEM_TYPE = "Payment"
    /**
     * DAR-BE-318 (plan 3b-2b, Ruling 3b2b-12): the field a SALES_LINES line with no HotWax line id is written with ("Y"),
     * after the projection. The connector's declared Keep line (data/NetSuiteConnectorSeedData.xml, keepLinesJson) sets it
     * aside in Spark as "0:orderLineId", as the extractor did. It is a field like any other: downloads and the run builder
     * show it (the NETSUITE_SUITEQL row's queryTemplateFieldsJson in data/NetSuiteConnectorSeedData.xml, DAR-BE-311;
     * NsSuiteQlTemplateFieldsSyncTests keeps it equal).
     */
    static final String UNKEYED_LINE_FIELD = "nsUnkeyedLine"
    /** The fields SALES_LINES derives itself, beside the template's row columns (TEMPLATE_RECORD_COLUMNS). */
    static final List<String> DERIVED_SALES_LINES_FIELDS = [UNKEYED_LINE_FIELD].asImmutable()

    static Map<String, Object> mapRowToRecord(Map<String, Object> spec, Map<String, Object> row) {
        if (row == null) return [:]
        Map<String, Object> record = [:]
        for (Map<String, Object> field : (List<Map<String, Object>>) spec.get("fields")) {
            Object value = row.get(field.get("rowKey"))
            String column = ((String) field.get("sourceColumn")).trim()
            record.put((String) field.get("recordFieldName"), LINE_ITEMS.matcher(column).matches() ? lineItems(value) :
                    LINKED_RECORDS.matcher(column).matches() ? linkedRecords(value) :
                    LINE_LINKED.matcher(column).matches() || LINKED_LOCATIONS.matcher(column).matches() ?
                            (text(value)?.split(/\|/)?.toList()?.unique() ?: []) : text(value))
        }
        // Columns the TEMPLATE adds, as opposed to the ones an operator configured. Without this the
        // query selected `contradiction` and the record dropped it — 57 findings arrived with no
        // disagreement value at all, because mapping only walked the configured projection.
        TEMPLATE_RECORD_COLUMNS.each { String rowKey, String recordFieldName ->
            if (row.containsKey(rowKey)) record.put(recordFieldName, text(row.get(rowKey)))
        }

        String originFieldName = (String) spec.get("originFieldName")
        if (originFieldName) {
            // Present on EVERY record on purpose. An EXCLUDE_IN rule keeps a record that lacks the
            // field it filters on ("exclude these values" cannot match an absent value), so a null
            // join key is not by itself excludable. This gives the operator a concrete value to write
            // a rule against: EXCLUDE_IN orderOrigin = NETSUITE_NATIVE.
            // Since DAR-BE-054 an INCLUDE_IN rule DOES reject a record with no usable value, but that
            // is no reason to stop stamping this one — a rule reading "only HOTWAX" should say so on
            // its own terms, not work by accident because the field happened to be missing.
            record.put(originFieldName,
                    row.get(spec.get("joinKeyRowKey")) != null ? ORIGIN_HOTWAX : ORIGIN_NETSUITE_NATIVE)
        }
        // DAR-BE-318: a dataset read's record carries the stamp its copy merges by, never the two raw stamp columns
        if (spec.get("stamped")) record.put(CHANGE_STAMP_FIELD, changeStamp(row.get(HEADER_STAMP_KEY), row.get(LINE_STAMP_KEY)))
        return record
    }

    /** SuiteQL decorates every row with a "links" array; it is transport metadata, not record data. */
    /**
     * DAR-UI-050. What a written finding may ask about: list fields by display name, a record's items on backorder
     * (its lines added up), its total; any custom body field (custbody_...) as the text it holds.
     */
    static final Map<String, String> MATCH_COLUMNS = [
            status          : "BUILTIN.DF(t.status)",
            shipmethod      : "BUILTIN.DF(t.shipmethod)",
            itemsbackordered: "(SELECT SUM(mb.quantitybackordered) FROM transactionline mb WHERE mb.transaction = t.id AND mb.mainline = 'F')",
            total           : "t.foreigntotal",
            otherrefnum     : "t.otherrefnum",
    ].asImmutable()
    /** STARTS_WITH (DAR-BE-095): a reference that begins with a value, e.g. otherrefnum WTY- (a warranty replacement). */
    static final List<String> MATCH_OPS = ["IN", "GT", "NOT_EMPTY", "STARTS_WITH"].asImmutable()

    private static String matchColumn(String fieldId) {
        if (MATCH_COLUMNS.containsKey(fieldId)) return MATCH_COLUMNS[fieldId]
        if (fieldId ==~ /custbody_[a-z0-9_]+/) return "t.${fieldId}".toString()
        throw new IllegalArgumentException("'${fieldId}' is not a field a finding can ask about")
    }

    /** Every condition holds: IN names values (NO_VALUE = empty), GT a number the field is more than, NOT_EMPTY any value. */
    private static String matchPredicate(Map<String, Object> spec) {
        List<Map<String, Object>> rules = (List<Map<String, Object>>) spec.get("matchRules")
        return "(" + rules.collect { Map<String, Object> r ->
            String column = matchColumn((String) r.get("fieldId"))
            List<String> values = (List<String>) r.get("values")
            if (r.get("op") == "GT") return "${column} > ${values[0]}".toString()
            if (r.get("op") == "NOT_EMPTY") return "${column} IS NOT NULL".toString()
            if (r.get("op") == "STARTS_WITH") return "(${values.collect { "${column} LIKE '${it}%'" }.join(' OR ')})".toString()
            List<String> named = values.findAll { it != "NO_VALUE" }
            List<String> parts = []
            if (named) parts << "${column} IN (${named.collect { "'${it}'" }.join(', ')})".toString()
            if (values.contains("NO_VALUE")) parts << "${column} IS NULL".toString()
            return parts.size() == 1 ? parts[0] : "(${parts.join(' OR ')})".toString()
        }.join(" AND ") + ")"
    }

    /** DAR-BE-118 / DAR-BE-119: most keys one read by key asks for; SuiteQL refuses a longer IN list. */
    static final int MAX_LOOKUP_KEYS = 1000

    /**
     * DAR-BE-118 / DAR-BE-119. The keys a read by key names: values of one of the query's own record fields (lookupKeyField),
     * at most MAX_LOOKUP_KEYS, of identifier characters only (they reach SuiteQL by interpolation).
     */
    static List<String> lookupKeyList(Object raw, Map<String, Object> spec) {
        keyColumn(spec, null)
        List<String> keys = ((raw ?: []) as List).collect { text(it) }.findAll { it }.unique() as List<String>
        if (keys.size() > MAX_LOOKUP_KEYS) throw new IllegalArgumentException("A read by key asks for at most ${MAX_LOOKUP_KEYS} keys, got ${keys.size()}")
        keys.each { if (!(it ==~ /[A-Za-z0-9#_.\-]{1,64}/)) throw new IllegalArgumentException("A key holds letters, digits, # _ . - only, got: ${it}") }
        return keys
    }

    /** The column a read by key matches: lookupKeyField's own source column, its alias dropped; a bare column is qualified. */
    private static String keyColumn(Map<String, Object> spec, String qualifier) {
        Map field = ((List<Map<String, Object>>) spec.get("fields")).find { it.get("recordFieldName") == spec.get("lookupKeyField") }
        if (field == null) throw new IllegalArgumentException("A read by key needs one of the query's fields, got: ${spec.get('lookupKeyField')}")
        String column = field.get("sourceColumn").toString().trim().replaceFirst(/(?i)\s+AS\s+\w+$/, "")
        return qualifier && column ==~ /\w+/ ? "${qualifier}.${column}".toString() : column
    }

    /**
     * DAR-BE-157: ACTIVE_ITEMS, the item read. No window. Its live flag is not computed here: whether NetSuite used an item
     * for HotWax is read apart (buildActiveItemsUsedQuery) and set by streamOrdersToWriter. As one query, the per-item test
     * timed out at 180 s a page on gorjana; as two, the used-items read is four pages well inside it.
     */
    private static String buildActiveItemsQuery(Map<String, Object> spec, String asOfDate) {
        requireIsoDate(asOfDate, "asOfDate")
        String byKey = spec.get("lookupKeys") ? population(spec, null, null, null, "i") : ""
        StringBuilder extra = new StringBuilder()
        for (Map<String, Object> f : (List<Map<String, Object>>) spec.get("fields")) {
            String c = ((String) f.get("sourceColumn")).trim()
            if (ACTIVE_ITEM_COLUMNS.contains(c)) continue
            // A tenant's own column, qualified with the item alias: custitem1 -> i.custitem1, BUILTIN.DF(custitem1) AS x ->
            // BUILTIN.DF(i.custitem1) AS x.
            extra.append(", ").append(IDENTIFIER.matcher(c).matches() ? "i." + c : c.replaceFirst(/\(\s*([A-Za-z_]\w*)\s*([,)])/, '(i.$1$2'))
        }
        return ("SELECT i.id, i.itemid, i.itemtype, TO_CHAR(i.createddate, 'YYYY-MM-DD') AS created${extra} " +
                "FROM item i WHERE i.isinactive = 'F' AND i.itemtype IN (${ACTIVE_ITEM_TYPES.collect { "'${it}'" }.join(', ')}) " +
                byKey + "ORDER BY i.id").toString()
    }

    /**
     * DAR-BE-157: the items NetSuite used for HotWax in the last ACTIVE_ITEM_DAYS: a line on a sales order HotWax sent (it
     * carries the HotWax order id), a transfer order or a purchase order (HotWax imports and receives both), as many of those
     * as the query's usedTransactionTypes names. Read by key, narrowed to those items.
     */
    static String buildActiveItemsUsedQuery(Map<String, Object> spec, String asOfDate) {
        requireIsoDate(asOfDate, "asOfDate")
        String cutoff = java.time.LocalDate.parse(asOfDate).minusDays(ACTIVE_ITEM_DAYS).toString()
        List<String> keys = (List<String>) spec.get("lookupKeys")
        String byKey = keys ? "AND tl.item IN (${keys.collect { "'${it}'" }.join(', ')}) ".toString() : ""
        List<String> types = (List<String>) (spec.get("usedTransactionTypes") ?: ACTIVE_ITEM_USE_TYPES)
        List<String> others = types.findAll { it != "SalesOrd" }
        List<String> uses = (types.contains("SalesOrd") ? ["(t.type = 'SalesOrd' AND t.${HOTWAX_ORDER_ID_COLUMN} IS NOT NULL)".toString()] : []) +
                (others ? ["t.type IN (${others.collect { "'${it}'" }.join(', ')})".toString()] : [])
        String use = uses.size() == 1 && !types.contains("SalesOrd") ? uses[0] : "(${uses.join(' OR ')})"
        return ("SELECT DISTINCT tl.item AS item FROM transactionline tl JOIN transaction t ON t.id = tl.transaction " +
                "WHERE t.trandate >= TO_DATE('${cutoff}', 'YYYY-MM-DD') AND ${use} " +
                // a line with no item (a header or a summary line) is no item's use; kept out, a NULL would sort last and be
                // read or not by page size alone (DAR-OPS-029 S41a)
                "AND tl.item IS NOT NULL " +
                byKey + "ORDER BY tl.item").toString()
    }

    /** Created in the last NEW_ITEM_DAYS: a new item is live before anything uses it (it must reach HotWax first). */
    private static boolean isNewItem(Object created, String asOfDate) {
        String day = created?.toString()?.trim()
        if (!(day ==~ /\d{4}-\d{2}-\d{2}/) || !asOfDate) return false
        return !java.time.LocalDate.parse(day).isBefore(java.time.LocalDate.parse(asOfDate).minusDays(NEW_ITEM_DAYS))
    }

    /**
     * The records a query reads: its window, or, read by key, the records whose key column holds one of lookupKeys. DAR-BE-156:
     * lookupWithinWindow keeps the window as well (an audit re-check), so the date index bounds the read, not a scan of history.
     */
    private static String population(Map<String, Object> spec, String dateColumn, String fromDate, String toDate, String qualifier) {
        List<String> keys = (List<String>) spec.get("lookupKeys")
        String byKey = keys ? "AND ${keyColumn(spec, qualifier)} IN (${keys.collect { "'${it}'" }.join(', ')}) ".toString() : ""
        // DAR-BE-318: a read by what changed is bounded below only (ruling 3b1-6)
        if (spec.get("changedSince")) {
            if (keys && !(spec.get("lookupWithinWindow") && fromDate)) return byKey
            return byKey + changedSinceClause(fromDate, qualifier)
        }
        if (keys && !(spec.get("lookupWithinWindow") && fromDate && toDate)) return byKey
        String column = qualifier ? "${qualifier}.${dateColumn}" : dateColumn
        // DAR-BE-431: a batch of orders whose linked documents changed, in the window, less those the change read itself holds
        List<String> batch = (List<String>) spec.get("linkedBatchIds")
        if (batch) {
            String q = qualifier ? "${qualifier}." : ""
            String ids = batch.join(", ")
            return ("AND ${column} >= TO_DATE('${fromDate}', 'YYYY-MM-DD') AND ${column} < TO_DATE('${toDate}', 'YYYY-MM-DD') " +
                    "AND ${q}id IN (${ids}) AND ${q}id NOT IN (SELECT x.id FROM transaction x WHERE x.id IN (${ids}) " +
                    changedFromClause(spec, dateColumn, "x") + ") ").toString()
        }
        // DAR-BE-320: an audit's read of the window's records that changed since changedFrom keeps the window
        String changed = spec.get("changedFrom") ? changedFromClause(spec, dateColumn, qualifier) : ""
        return (byKey + "AND ${column} >= TO_DATE('${fromDate}', 'YYYY-MM-DD') " +
                "AND ${column} < TO_DATE('${toDate}', 'YYYY-MM-DD') " + changed).toString()
    }

    /**
     * DAR-BE-320. The extract's changedSince, an audit's daily read: instead of every record of the window, the window's
     * records (its dateColumn in [windowStart, windowEnd), as a run reads) that could have moved since changedSince's day
     * (changedFromClause): the header or a line changed, the record is dated from that day on, an order with a line in a
     * liveLineStates state, or, with omsChangedStatusIds, an order HotWax's open-order snapshots say changed since the
     * basis read (changedOrderIds, which the extract asks HotWax first: askHotWaxForChanges). Refused, before any request,
     * with lookupKeys or windowFieldName darpanStamp, and for a query whose records can move while nothing here says so
     * (changedReadProblem). The caller then reads the whole window.
     * Absent: the spec is returned untouched.
     */
    static Map<String, Object> applyChangedSince(Map<String, Object> spec, Object changedSince) {
        if (changedSince == null || !changedSince.toString().trim()) return spec
        if (spec.get("lookupKeys")) {
            throw new IllegalArgumentException("A NetSuite read is by key or by what changed since an instant, not both")
        }
        if (spec.get("changedSince")) {
            throw new IllegalArgumentException("A NetSuite read takes changedSince or windowFieldName ${CHANGE_STAMP_FIELD}, not both")
        }
        String problem = changedReadProblem(spec)
        if (problem) throw new IllegalArgumentException("${CHANGED_READ_REFUSED}: ${problem}".toString())
        // DAR-BE-431 (Aditi 2026-12-09, choice (a)): the weekly backstop. A linked record deleted leaves no stamp of its own;
        // its order's line stamp moved in every case measured, and once a week the query is read whole to prove it.
        if (linkedChangeTypes(spec) && todayForWeeklyRead.call().dayOfWeek == WEEKLY_WHOLE_READ_DAY) {
            throw new IllegalArgumentException(("${CHANGED_READ_REFUSED}: NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} reads " +
                    "other transactions, so on ${WEEKLY_WHOLE_READ_DAY.toString().toLowerCase().capitalize()}s its whole window is read: " +
                    "the weekly check that no deleted linked record was missed").toString())
        }
        spec.put("changedFrom", toSuiteQlDate(changedSince))
        return spec
    }

    /**
     * DAR-BE-320. How a refusal to read a query by change begins: darpan's AuditRecentReadSupport.CHANGED_READ_REFUSED
     * matches it to read that check's whole window instead (any other failure fails the read).
     */
    static final String CHANGED_READ_REFUSED = "Not read by what changed"

    /** DAR-BE-320. Most HotWax orders an audit's read by change names (one IN list; SuiteQL refuses a longer one). */
    static final int MAX_CHANGED_ORDER_IDS = MAX_LOOKUP_KEYS

    /**
     * DAR-BE-431. Most batches of MAX_LOOKUP_KEYS orders whose linked documents changed that one read by change takes beside
     * itself (20,000 orders; gorjana's BFCM peak was 9,074 with a fulfillment changed in 10 days). More is refused and darpan
     * reads the whole window, today's read: a low cap costs speed, never a record.
     */
    static final int MAX_LINKED_CHANGED_BATCHES = 20

    /**
     * DAR-BE-431. The day a query with linked columns is read whole instead of by change: Thursday, NetSuite's quietest day
     * (gorjana Nov 9-Dec 6, read-only 2026-12-09: 106,729 transactions created and 114,097 modified on Thursdays against
     * 130,512-184,770 and 136,312-166,971 on the other days; Thanksgiving fell in it).
     */
    static final DayOfWeek WEEKLY_WHOLE_READ_DAY = DayOfWeek.THURSDAY

    /** DAR-BE-431. Today, for the weekly whole read: the UTC day (a US or EU morning run is the same day there). A seam. */
    static Closure<LocalDate> todayForWeeklyRead = { -> LocalDate.now(ZoneOffset.UTC) }

    static void resetForTests() {
        todayForWeeklyRead = { -> LocalDate.now(ZoneOffset.UTC) }
    }

    /**
     * DAR-BE-320. The HotWax orders that changed since the basis read (DAR-BE-455: closed, or a line's status moved, between
     * its open-order snapshot and today's): each is read again whatever NetSuite's stamps say (a line HotWax cancels moves no
     * NetSuite stamp). At most MAX_CHANGED_ORDER_IDS,
     * each of identifier characters (they reach SuiteQL by interpolation); more is refused, and the audit reads the whole
     * window that morning.
     */
    static Map<String, Object> applyChangedOrderIds(Map<String, Object> spec, Collection<String> orderIds) {
        List<String> ids = ((orderIds ?: []) as List).collect { text(it) }.findAll { it }.unique() as List<String>
        if (ids.size() > MAX_CHANGED_ORDER_IDS) {
            throw new IllegalArgumentException("${CHANGED_READ_REFUSED}: HotWax changed ${ids.size()} orders since then, more than " +
                    "the ${MAX_CHANGED_ORDER_IDS} one read can name")
        }
        ids.each {
            if (!(it ==~ /[A-Za-z0-9#_.\-]{1,64}/)) throw new IllegalArgumentException("${CHANGED_READ_REFUSED}: HotWax order id ${it} holds characters SuiteQL cannot be sent")
        }
        spec.put("changedOrderIds", ids)
        return spec
    }

    /** DAR-BE-455. The HotWax service naming the orders that changed since the basis read's open-order snapshots. */
    static final String HOTWAX_CHANGED_ORDER_IDS_SERVICE = "reconciliation.HotWaxOmsExtractionServices.read#HotWaxOmsChangedOrderIds"

    /** DAR-BE-455. The HotWax service that takes (or reuses) today's open-order snapshot for a window, for a read that only takes one. */
    static final String HOTWAX_OPEN_ORDER_SNAPSHOT_SERVICE = "reconciliation.HotWaxOmsExtractionServices.take#HotWaxOmsOpenOrderSnapshot"

    /**
     * DAR-BE-455. What a query with omsChangedStatusIds asks HotWax, before the query is built. Its orders' HotWax item
     * statuses can move while no NetSuite stamp does (a line HotWax cancels), so:
     * - a read by change (applyChangedSince set changedFrom) asks HOTWAX_CHANGED_ORDER_IDS_SERVICE which orders changed since
     *   the basis read's open-order snapshots (changeMarkSince, the change marks darpan kept from the last complete read;
     *   with the read's own changedSince, so HotWax also names an order imported late and dated before it) and reads them
     *   again (applyChangedOrderIds: its cap and id checks). No changeMarkSince, or a basis HotWax cannot use (basisUnusable:
     *   a snapshot pruned, of another connection or too narrow): refused (CHANGED_READ_REFUSED), and darpan reads the whole
     *   window, which takes a fresh mark. With takeChangeMark the same call takes today's snapshot and answers its mark.
     * - a whole-window read (no read by change, no read by key) with takeChangeMark takes today's snapshot
     *   (HOTWAX_OPEN_ORDER_SNAPSHOT_SERVICE, fromDate = changeMarkFromDate) and answers its mark, the basis of tomorrow's read.
     * Any other failed HotWax ask fails the read, never a refusal: a whole-window read after it would ask the same failing HotWax for
     * every order of the month. callHotWax(serviceName, parameters) runs a service and answers its result map (its errors
     * included). Answers [changeMark: the mark to answer or null, hotwaxChangedOrders: [count, calls] on a read by change or null].
     */
    static Map<String, Object> askHotWaxForChanges(Map<String, Object> spec, Object changedSince, Object changeMarkSince, Object takeChangeMark,
                                                   Object changeMarkFromDate, Object companyUserGroupId, Closure<Map> callHotWax) {
        Map<String, Object> answer = [changeMark: null, hotwaxChangedOrders: null] as Map<String, Object>
        if (!spec.get("omsChangedStatusIds")) return answer
        boolean taking = takeChangeMark == true
        if (taking && changeMarkFromDate == null) {
            throw new IllegalArgumentException("takeChangeMark needs changeMarkFromDate, the audit window's first instant")
        }
        String query = (String) spec.get("nsSuiteQlSourceQueryId")
        if (spec.get("changedFrom")) {
            List<String> marks = (changeMarkSince?.toString()?.split(",")?.toList() ?: []).collect { text(it) }.findAll { it }.unique() as List<String>
            if (!marks) {
                throw new IllegalArgumentException(("${CHANGED_READ_REFUSED}: NetSuite query ${query} asks HotWax which orders changed, " +
                        "and the last complete read left no HotWax open-order snapshot to compare with (changeMarkSince)").toString())
            }
            Map<String, Object> parameters = [omsRestSourceConfigId: spec.get("omsStatusConfigId"), changeMarkSince: marks.join(","),
                                              changedSince         : changedSince, companyUserGroupId: companyUserGroupId] as Map<String, Object>
            if (taking) parameters.putAll([takeChangeMark: true, changeMarkFromDate: changeMarkFromDate])
            Map result = askHotWax(callHotWax, HOTWAX_CHANGED_ORDER_IDS_SERVICE, parameters, "HotWax changed orders read failed", true)
            Collection<String> orderIds = (Collection<String>) (result.get("orderIds") ?: [])
            applyChangedOrderIds(spec, orderIds)
            answer.put("changeMark", taking ? text(result.get("changeMark")) : null)
            answer.put("hotwaxChangedOrders", [count: orderIds.size(), calls: result.get("calls")] as Map<String, Object>)
        } else if (taking && !spec.get("lookupKeys")) {
            Map result = askHotWax(callHotWax, HOTWAX_OPEN_ORDER_SNAPSHOT_SERVICE,
                    [omsRestSourceConfigId: spec.get("omsStatusConfigId"), fromDate: changeMarkFromDate,
                     companyUserGroupId   : companyUserGroupId] as Map<String, Object>, "HotWax open-order snapshot failed", false)
            answer.put("changeMark", text(result.get("changeMark")))
        }
        return answer
    }

    /**
     * DAR-BE-455. One HotWax ask; anything but an ok answer (an error, a throw) is an IllegalStateException naming why. With
     * basisRefusal, a failed answer saying basisUnusable is a refusal instead (CHANGED_READ_REFUSED): the basis snapshots
     * cannot be compared with, so darpan reads the whole window.
     */
    private static Map askHotWax(Closure<Map> callHotWax, String serviceName, Map<String, Object> parameters, String failure,
                                 boolean basisRefusal) {
        Map result
        try {
            result = callHotWax.call(serviceName, parameters)
        } catch (RuntimeException e) {
            throw new IllegalStateException("${failure}: ${e.message ?: e.toString()}".toString(), e)
        }
        if (result?.get("ok")) return result
        if (basisRefusal && result?.get("basisUnusable") == true) {
            throw new IllegalArgumentException(("${CHANGED_READ_REFUSED}: the last complete read's HotWax snapshot cannot be used " +
                    "(${result.get('errors') ?: []})").toString())
        }
        throw new IllegalStateException("${failure}: ${result?.get('errors') ?: []}".toString())
    }

    /**
     * DAR-BE-320. Why a query cannot be read by what changed, or null. Its records must come from transaction lines with no
     * value read off other transactions (keptCopyProblem's own tests: those move while neither stamp does), and a value read
     * off HotWax must be covered: item statuses by omsChangedStatusIds (HotWax's open-order snapshots bring a changed order back); shipments
     * (omsShipGroupsField) have no change signal, so such a query is never read so.
     */
    private static String changedReadProblem(Map<String, Object> spec) {
        Map<String, Object> withoutOms = new LinkedHashMap<String, Object>(spec)
        withoutOms.remove("omsStatusConfigId")
        withoutOms.remove("omsShipGroupsField")
        // DAR-BE-431: a linked column is read by change through its linked documents' stamps (linkedChangedQueries)
        String problem = keptCopyProblem(withoutOms, true)
        if (problem) return problem
        String query = (String) spec.get("nsSuiteQlSourceQueryId")
        if (spec.get("omsShipGroupsField")) {
            return "NetSuite query ${query} counts each order's HotWax shipments, which change with no signal to read them by".toString()
        }
        if (spec.get("omsStatusConfigId") && !spec.get("omsChangedStatusIds")) {
            return ("NetSuite query ${query} asks HotWax for each record's status (omsStatusConfigId), which changes there while no NetSuite stamp " +
                    "moves; set omsChangedStatusIds so the orders HotWax changed are read as well").toString()
        }
        if (spec.get("omsChangedStatusIds")) {
            Map field = ((List<Map<String, Object>>) spec.get("fields")).find { it.get("recordFieldName") == spec.get("omsStatusKeyField") }
            if (!(field?.get("sourceColumn")?.toString()?.trim() ==~ /[A-Za-z_][A-Za-z0-9_]*/)) {
                return "NetSuite query ${query} names the HotWax order by ${spec.get('omsStatusKeyField')}, not a plain column the orders HotWax changed can be read by".toString()
            }
        }
        return null
    }

    /**
     * DAR-BE-320. A read by change's condition (spec.changedFrom, a SuiteQL day), on whole transactions: the header or any
     * line changed from that day, the record is dated from it (its dateColumn), an order with a keyed line in a
     * liveLineStates state, or one of changedOrderIds. Whole orders, so an order the read holds holds all its lines: a
     * re-check by order key asks only for orders the read lacks.
     */
    private static String changedFromClause(Map<String, Object> spec, String dateColumn, String qualifier) {
        String q = qualifier ? "${qualifier}." : ""
        String from = "TO_DATE('${spec.get('changedFrom')}', 'YYYY-MM-DD')"
        List<String> terms = ["${q}lastmodifieddate >= ${from}".toString(),
                              "${q}id IN (SELECT cl.transaction FROM transactionline cl WHERE cl.linelastmodifieddate >= ${from})".toString(),
                              "${q}${dateColumn} >= ${from}".toString()]
        List<String> live = (List<String>) (spec.get("liveLineStates") ?: [])
        if (live) {
            String lineKey = (String) spec.get("lineKeyColumn")
            terms << ("${q}id IN (SELECT ll.transaction FROM transactionline ll WHERE ll.mainline = 'F' AND ll.${lineKey} IS NOT NULL " +
                    "AND ${LINE_STATE_CASE.replace('tl.', 'll.')} IN ${inList(live)})").toString()
        }
        List<String> orderIds = (List<String>) (spec.get("changedOrderIds") ?: [])
        if (orderIds) terms << "${q}${hotwaxOrderColumn(spec)} IN ${inList(orderIds)}".toString()
        // DAR-BE-431: the orders whose linked documents changed, when one read can name them
        List<String> linkedIds = (List<String>) (spec.get("linkedChangedIds") ?: [])
        if (linkedIds) terms << "${q}id IN (${linkedIds.join(', ')})".toString()
        return "AND (${terms.join(' OR ')}) ".toString()
    }

    /** DAR-BE-320. The column holding the HotWax order id: omsStatusKeyField's own source column, a bare identifier. */
    private static String hotwaxOrderColumn(Map<String, Object> spec) {
        Map field = ((List<Map<String, Object>>) spec.get("fields")).find { it.get("recordFieldName") == spec.get("omsStatusKeyField") }
        String column = field?.get("sourceColumn")?.toString()?.trim()
        if (!(column ==~ /[A-Za-z_][A-Za-z0-9_]*/)) {
            throw new IllegalArgumentException("omsStatusKeyField ${spec.get('omsStatusKeyField')} must be a plain column to read changed HotWax orders by")
        }
        return column
    }

    private static String changedSinceClause(String fromDate, String qualifier) {
        String q = qualifier ? "${qualifier}." : ""
        String from = "TO_DATE('${fromDate}', 'YYYY-MM-DD')"
        return ("AND (${q}lastmodifieddate >= ${from} OR ${q}id IN (SELECT cl.transaction FROM transactionline cl " +
                "WHERE cl.linelastmodifieddate >= ${from})) ").toString()
    }

    /**
     * DAR-BE-318 (rulings 3b1-5, P3b1-12). A dataset read's two stamp columns after the configured ones, or "" for any other
     * read: the header's lastmodifieddate and its newest line's linelastmodifieddate, each as session-zone wall clock to the
     * second (TO_CHAR; the raw columns come back day-only), the line's TO_CHAR inside its sub-select. {@code outer} names the transaction as the query does ("t", or
     * the table in RECORDS, which has no alias); {@code qualifier} is what its own columns are prefixed with.
     */
    private static String stampColumns(Map<String, Object> spec, String outer, String qualifier) {
        if (!spec.get("stamped")) return ""
        String header = qualifier ? "${qualifier}.lastmodifieddate" : "lastmodifieddate"
        return (", TO_CHAR(${header}, '${STAMP_FORMAT}') AS ${HEADER_STAMP_KEY}, " +
                // TO_CHAR inside the sub-select: SuiteQL refuses TO_CHAR around a scalar sub-select (400, "Invariant check for
                // stage 'INPUT' failed"; probed read-only 2026-11-20, aliased and unaliased)
                "(SELECT TO_CHAR(MAX(sl.linelastmodifieddate), '${STAMP_FORMAT}') FROM transactionline sl " +
                "WHERE sl.transaction = ${outer}.id) AS ${LINE_STAMP_KEY}").toString()
    }

    /**
     * DAR-BE-318 plan 3b-1 (rulings 3b1-4, P3b1-14). Reads the extractor's windowFieldName and datasetRead onto the spec, or
     * refuses them:
     * <ul>
     * <li>windowFieldName blank, or the query's own dateColumn: the read windows on that column, as every run read does.
     *     With datasetRead (a dataset's full read) each record also carries CHANGE_STAMP_FIELD (spec.stamped).</li>
     * <li>windowFieldName CHANGE_STAMP_FIELD: a dataset's daily read, by what changed since the window start, with no upper
     *     bound (spec.changedSince, spec.stamped).</li>
     * <li>any other windowFieldName is refused by name.</li>
     * </ul>
     * A stamped read of a template other than KEPT_COPY_TEMPLATES, of a table with no transaction lines, or of a spec whose
     * values move while neither stamp does (a field read off linked transactions, the HotWax status or shipments), is
     * refused, so a dataset on one fails its first read and never builds a copy. With neither parameter the spec is returned untouched:
     * no key is added, and every query is the one a run sends today.
     */
    static Map<String, Object> applyReadMode(Map<String, Object> spec, Object windowFieldName, Object datasetRead) {
        String field = text(windowFieldName)
        String dateColumn = (String) spec.get("dateColumn")
        boolean changedSince = field == CHANGE_STAMP_FIELD
        if (field && !changedSince && field != dateColumn) {
            throw new IllegalArgumentException("NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} windows on ${dateColumn} " +
                    "or, read by what changed, ${CHANGE_STAMP_FIELD}; it cannot window on ${field}")
        }
        boolean stamped = changedSince || datasetRead == true || "true".equalsIgnoreCase(text(datasetRead))
        if (!stamped) return spec
        String problem = keptCopyProblem(spec)
        if (problem) throw new IllegalArgumentException(problem)
        spec.put("stamped", true)
        if (changedSince) spec.put("changedSince", true)
        return spec
    }

    /**
     * Why the spec's query cannot be kept as a copy read by what changed, or null when it can. linkedReadable (an audit's read
     * by change, DAR-BE-431) lets linked columns through: that read also reads the orders whose linked documents changed.
     * A kept copy has no such read and still refuses them.
     */
    private static String keptCopyProblem(Map<String, Object> spec, boolean linkedReadable = false) {
        String template = (String) (spec.get("queryTemplate") ?: TEMPLATE_RECORDS)
        if (!KEPT_COPY_TEMPLATES.contains(template)) {
            return ("NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} uses the ${template} template, which cannot be kept as a " +
                    "copy: its records depend on other transactions or have no window, and neither the header nor the line stamp " +
                    "moves when those do. Only ${KEPT_COPY_TEMPLATES.join(' and ')} queries can be kept").toString()
        }
        if (spec.get("fromTable") != DEFAULT_FROM_TABLE) {
            return ("NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} reads ${spec.get('fromTable')}, which has no transaction " +
                    "lines to stamp; only ${KEPT_COPY_TEMPLATES.join(' and ')} queries over ${DEFAULT_FROM_TABLE} can be kept").toString()
        }
        // DAR-BE-318 I2: values that move while neither stamp does. A changed-since read never re-reads such a record, and the
        // weekly full read would count every moved value as a miss.
        List<String> fromOms = ["omsStatusConfigId", "omsShipGroupsField"].findAll { spec.get(it) }
        if (fromOms) {
            return ("NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} cannot be kept as a copy: it asks HotWax for each record's " +
                    "status or shipments (${fromOms.join(', ')}), which change there while neither NetSuite stamp moves").toString()
        }
        List<String> linked = ((List<Map<String, Object>>) (spec.get("fields") ?: [])).findAll { Map<String, Object> f ->
            String col = ((String) f.get("sourceColumn") ?: "").trim()
            [LINKED, LINKED_RECORDS, LINKED_LOCATIONS, LINE_LINKED, DEPOSIT_WHEN].any { it.matcher(col).matches() }
        }.collect { "${it.get('recordFieldName')} (${((String) it.get('sourceColumn')).trim()})".toString() }
        if (linked && !linkedReadable) {
            return ("NetSuite query ${spec.get('nsSuiteQlSourceQueryId')} cannot be kept as a copy: ${linked.join(', ')} " +
                    "read${linked.size() == 1 ? 's' : ''} other transactions, and neither the header nor the line stamp moves when those do").toString()
        }
        return null
    }

    /**
     * DAR-BE-318 (ruling 3b1-6). The exclusive end day a read sends SuiteQL, from the day the dispatcher sent: none for a read
     * by what changed; the day after for a dataset's full read, so today's transactions are in it (the dispatcher sends today,
     * and SuiteQL's end is exclusive); the day as sent for every other read. Null stays null (a read with no window).
     */
    static String readThruDate(Map<String, Object> spec, String thruDate) {
        if (spec.get("changedSince")) return null
        if (thruDate == null || !spec.get("stamped")) return thruDate
        requireIsoDate(thruDate, "toDate")
        return LocalDate.parse(thruDate).plusDays(1).toString()
    }

    /**
     * DAR-BE-318 (ruling P3b1-12). CHANGE_STAMP_FIELD of a row: the later of its header and newest-line stamps, both
     * session-zone wall clock (yyyy-MM-dd HH:mm:ss), as an ISO-8601 UTC instant. A missing line stamp (an order with no lines)
     * leaves the header's. Throws when neither is there or one is unreadable: a record stamped wrongly would merge as older
     * than the copy's and its change would be lost, so the read fails instead.
     */
    static String changeStamp(Object headerStamp, Object lineStamp) {
        Instant header = stampInstant(headerStamp), line = stampInstant(lineStamp)
        if (header == null && line == null) throw new IllegalStateException("A NetSuite record came back with no lastmodifieddate")
        return (header == null || (line != null && line.isAfter(header)) ? line : header).toString()
    }

    private static Instant stampInstant(Object value) {
        String s = text(value)
        if (!s) return null
        try {
            return LocalDateTime.parse(s, STAMP_PARSER).atZone(SESSION_ZONE).toInstant()
        } catch (Exception e) {
            throw new IllegalStateException("A NetSuite stamp came back as '${s}', not as yyyy-MM-dd HH:mm:ss".toString(), e)
        }
    }

    /** A written finding's conditions, stored as JSON [{fieldId, op, values}]; fields and values reach SuiteQL. */
    private static List<Map<String, Object>> parseMatchRules(Object raw) {
        return ruleMaps(raw, "matchRules").collect { Map m ->
            String fieldId = text(m.get("fieldId"))
            if (!fieldId) throw new IllegalArgumentException("matchRules needs a field")
            matchColumn(fieldId)
            String op = (text(m.get("op")) ?: "IN").toUpperCase()
            if (!MATCH_OPS.contains(op)) throw new IllegalArgumentException("matchRules op must be one of ${MATCH_OPS}, got: ${op}")
            List<String> values = ((m.get("values") ?: []) as List).collect { text(it) }.findAll { it } as List<String>
            // DAR-BE-095: NOT_EMPTY is "has a value" without reading it as a number (GT 0 on a text field makes SuiteQL
            // convert every scanned row and refuse the search when one is not a number). It takes no values.
            if (op == "NOT_EMPTY") {
                if (values) throw new IllegalArgumentException("matchRules 'has a value' takes no values, got: ${values}")
                return [fieldId: (Object) fieldId, op: (Object) op, values: (Object) []] as Map<String, Object>
            }
            if (!values) throw new IllegalArgumentException("matchRules field ${fieldId} needs a value")
            // LIKE's own wildcards (% and _) are refused, so a prefix means exactly its letters.
            if (op == "STARTS_WITH" && values.any { !(it ==~ /[A-Za-z0-9#\-]{1,40}/) }) {
                throw new IllegalArgumentException("matchRules 'starts with' takes letters, digits, # and -, got: ${values}")
            }
            if (op == "GT" && !(values.size() == 1 && values[0] ==~ /-?\d+(\.\d+)?/)) {
                throw new IllegalArgumentException("matchRules 'more than' needs one number, got: ${values}")
            }
            values.each { String v ->
                if (v.contains("'") || v.length() > 100) throw new IllegalArgumentException("matchRules values may not contain a quote: ${v}")
                requireSafeFragment("'${v}'".toString(), "matchRules")   // as the quoted literal it becomes (OC221)
            }
            [fieldId: (Object) fieldId, op: (Object) op, values: (Object) values] as Map<String, Object>
        }
    }

    /**
     * DAR-UI-050. The stage's exceptions, stored as JSON [{fieldId, values}]. Every field id and value reaches SuiteQL
     * by interpolation, so a field id must be an identifier and a value may not hold a quote.
     */
    private static List<Map<String, Object>> parseWaiveRules(Object raw) {
        return ruleMaps(raw, "waiveRules").collect { Map m ->
            String fieldId = text(m.get("fieldId"))
            if (!fieldId || !(fieldId ==~ /[a-z][a-z0-9_]*/)) throw new IllegalArgumentException("waiveRules field must be a field id, got: ${fieldId}")
            List<String> values = ((m.get("values") ?: []) as List).collect { text(it) }.findAll { it } as List<String>
            if (!values) throw new IllegalArgumentException("waiveRules field ${fieldId} needs values")
            values.each { String v ->
                // Values reach SuiteQL as quoted literals, so a quote is refused rather than escaped.
                if (v.contains("'") || v.length() > 100) throw new IllegalArgumentException("waiveRules values may not contain a quote: ${v}")
                requireSafeFragment("'${v}'".toString(), "waiveRules")   // as the quoted literal it becomes (OC221)
            }
            [fieldId: (Object) fieldId, values: (Object) values] as Map<String, Object>
        }
    }

    /** A rule list stored as JSON (or already parsed): its entries, each a Map, or none; anything else is refused by label. */
    private static List<Map> ruleMaps(Object raw, String label) {
        Object parsed = raw instanceof String ? (text(raw) ? new JsonSlurper().parseText((String) raw) : null) : raw
        if (parsed == null) return []
        if (!(parsed instanceof List)) throw new IllegalArgumentException("${label} must be a list, got: ${raw}")
        return ((List) parsed).collect { Object o ->
            if (!(o instanceof Map)) throw new IllegalArgumentException("${label} holds a non-rule: ${o}")
            (Map) o
        } as List<Map>
    }

    /**
     * DAR-BE-073. Stages reached by a shared field rather than the link table, stored as JSON
     * [{recordType, startField, stageField}]: a record of recordType whose stageField equals the start record's startField
     * (a credit memo carrying the return's custbody_hc_return_id). Both field ids reach SuiteQL by interpolation, so they
     * must be plain identifiers. Answers recordType -> [startField, stageField].
     *
     * DAR-UI-052. A composite stage (LifecycleStageCompiler.COMPOSITE_STAGES, e.g. Settled) carries anyOf instead: its
     * alternatives, each a record type from the lifecycle whitelist, linked (no fields), carrying a field, or naming in
     * stageField the internal id of a record reached through via. Answers Settled -> [anyOf: [...]].
     */
    private static Map<String, Map> parseStageReach(Object raw) {
        Object parsed = raw instanceof String ? (text(raw) ? new JsonSlurper().parseText((String) raw) : null) : raw
        if (parsed == null) return [:]
        if (!(parsed instanceof List)) throw new IllegalArgumentException("stageReach must be a list, got: ${raw}")
        Map<String, Map> out = [:]
        ((List) parsed).each { Object o ->
            if (!(o instanceof Map)) throw new IllegalArgumentException("stageReach holds a non-entry: ${o}")
            Map m = (Map) o
            String recordType = text(m.get("recordType"))
            if (!recordType) throw new IllegalArgumentException("stageReach needs a recordType, got: ${o}")
            requireIdentifier(recordType, "stageReach recordType")
            if (out.containsKey(recordType)) throw new IllegalArgumentException("stageReach names ${recordType} twice")
            if (LifecycleStageCompiler.isComposite(recordType)) {
                List alternatives = (List) (m.get("anyOf") ?: [])
                if (!alternatives) throw new IllegalArgumentException("stageReach ${recordType} needs anyOf, got: ${o}")
                out.put(recordType, [anyOf: alternatives.collect { Object a -> reachAlternative(a) }])
                return
            }
            out.put(recordType, reachFields(m, o))
        }
        return out
    }

    private static Map<String, String> reachFields(Map m, Object o) {
        String startField = text(m.get("startField"))
        String stageField = text(m.get("stageField"))
        if (!startField || !stageField) {
            throw new IllegalArgumentException("stageReach needs recordType, startField and stageField, got: ${o}")
        }
        [startField, stageField].each { String f ->
            if (!(f ==~ /[a-z][a-z0-9_]*/)) throw new IllegalArgumentException("stageReach field must be a field id, got: ${f}")
        }
        return [startField: startField, stageField: stageField]
    }

    private static Map reachAlternative(Object a) {
        if (!(a instanceof Map)) throw new IllegalArgumentException("stageReach anyOf holds a non-entry: ${a}")
        Map m = (Map) a
        String recordType = text(m.get("recordType"))
        if (!LifecycleStageCompiler.RECORD_TYPES.containsKey(recordType)) {
            throw new IllegalArgumentException("stageReach anyOf names '${recordType}', which is not a record type a lifecycle can use")
        }
        if (m.get("via") != null) {
            Map via = (Map) m.get("via")
            String viaType = text(via.get("recordType"))
            if (!LifecycleStageCompiler.RECORD_TYPES.containsKey(viaType)) {
                throw new IllegalArgumentException("stageReach via names '${viaType}', which is not a record type a lifecycle can use")
            }
            String stageField = text(m.get("stageField"))
            if (!(stageField ==~ /[a-z][a-z0-9_]*/)) throw new IllegalArgumentException("stageReach field must be a field id, got: ${stageField}")
            return [recordType: recordType, stageField: stageField, via: [recordType: viaType] + reachFields(via, a)]
        }
        return text(m.get("startField")) || text(m.get("stageField")) ? [recordType: recordType] + reachFields(m, a) : [recordType: recordType]
    }

    /** DAR-BE-073. The conditions a run snapshot reads once each, as the ids of the window's records that meet them. */
    static final String CONDITION_MISSING = "MISSING"
    static final String CONDITION_WAIVED = "WAIVED"
    static final String CONDITION_MATCHING = "MATCHING"

    /**
     * DAR-BE-073. The window's records meeting ONE condition, ids only: missing a stage (by its reach), named by the
     * spec's stage exceptions, or matching its written finding. One predicate per query on purpose: SuiteQL has silently
     * truncated results whose shape stacked several EXISTS-derived columns (57 of 4,327 rows, hasMore=false), and a
     * single NOT EXISTS is the shape every ABSENT check has already run in production.
     */
    static String buildConditionIdQuery(Map<String, Object> spec, String condition, String childRecordType,
                                        String fromDate, String toDate) {
        requireIsoDate(fromDate, "fromDate")
        requireIsoDate(toDate, "toDate")
        String predicate
        if (condition == CONDITION_MISSING) {
            if (!childRecordType) throw new IllegalArgumentException("a missing condition needs the stage's record type")
            requireIdentifier(childRecordType, "childRecordType")
            predicate = "NOT " + linkedChildPredicate(false, childRecordType, '', spec)
        } else if (condition == CONDITION_WAIVED) {
            String waived = waivePredicate(spec)
            if (!waived) throw new IllegalArgumentException("a waived condition needs the spec's waiveRules")
            predicate = "(${waived})"
        } else if (condition == CONDITION_MATCHING) {
            if (!spec.get("matchRules")) throw new IllegalArgumentException("a matching condition needs the spec's matchRules")
            predicate = matchPredicate(spec)
        } else {
            throw new IllegalArgumentException("unknown condition ${condition}")
        }
        String dateColumn = (String) spec.get("dateColumn")
        return "SELECT t.id AS id FROM ${spec.get('fromTable')} t WHERE t.type = '${spec.get('recordType')}' " +
                "AND t.${dateColumn} >= TO_DATE('${fromDate}', 'YYYY-MM-DD') " +
                "AND t.${dateColumn} < TO_DATE('${toDate}', 'YYYY-MM-DD') " +
                "AND ${predicate} ORDER BY t.id"
    }

    private static String text(Object value) {
        String s = value?.toString()?.trim()
        return s ? s : null
    }

    /** Every item id the used-items query names, paged to its end; past maxPages it fails (pageCeiling). */
    private static Set<String> readUsedItems(Map<String, Object> spec, String asOfDate, int pageSize, int maxPages, Closure pageFetcher) {
        Set<String> ids = new HashSet<String>()
        eachPage(buildActiveItemsUsedQuery(spec, asOfDate), pageSize, maxPages, pageFetcher) { List items ->
            for (Object it : items) ids.add(String.valueOf(((Map) it).get("item")))
        }
        return ids
    }

    /**
     * DAR-OPS-029 S41a (OC109). Every SuiteQL read pages by KEY, not offset. NetSuite is a live system: with offset paging over
     * ORDER BY id, a record that left the result between two pages (deleted, or edited out of the window or a changed-since
     * filter) shifted every later row back one, so a row was never read; one edited into the window behind the read shifted
     * them forward, so a row was read twice. Here each page is the same query with its ORDER BY columns selected as PAGE_KEY
     * (and PAGE_KEY_2) and, after the first page, only the rows after the last one read, always at offset 0, so a page boundary
     * never moves under the read. A record that joins behind the read is the next read's. Calls onPage(items) for each page and
     * answers how many pages were read. Fails, rather than return part of the result, at maxPages with more to come
     * (pageCeiling) and on an empty page that says more is coming (there is no row to continue after).
     */
    static int eachPage(String query, int pageSize, int maxPages, Closure pageFetcher, Closure onPage) {
        List<String> keys = pageKeys(query)
        List<String> last = null
        int pages = 0
        while (true) {
            Map page = (Map) pageFetcher.call(pagedQuery(query, keys, last), pageSize, 0)
            pages++
            List items = (List) (page?.get("items") ?: [])
            onPage.call(items)
            if (page?.get("hasMore") != true) return pages
            if (items.isEmpty()) {
                throw new IllegalStateException("NetSuite answered an empty page and said more is coming, so the read has no row to continue after.")
            }
            if (pages >= maxPages) throw pageCeiling(maxPages, pageSize)
            last = pageKeyOf((Map) items.get(items.size() - 1), keys.size())
        }
    }

    /** The columns a query is paged by: its final ORDER BY, one column or two, each a column or alias.column. */
    static List<String> pageKeys(String query) {
        int at = query.lastIndexOf("ORDER BY ")
        List<String> keys = at < 0 ? [] as List<String> : query.substring(at + "ORDER BY ".length()).split(",").collect { it.trim() } as List<String>
        if (!(keys.size() in [1, 2]) || keys.any { !(it ==~ /[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)?/) }) {
            throw new IllegalArgumentException("A paged NetSuite query must end ORDER BY one or two key columns, got: ...${query.takeRight(80)}".toString())
        }
        return keys
    }

    /**
     * The query for the page after last (null: the first page): the keys selected as PAGE_KEY/PAGE_KEY_2 and the rows after last.
     * DAR-BE-443: with from, only the rows whose first key is in [from, below) (below null: open above), so NetSuite reads that id
     * range by its index instead of scanning the whole window.
     */
    static String pagedQuery(String query, List<String> keys, List<String> last, Long from = null, Long below = null) {
        java.util.regex.Matcher head = query =~ /^SELECT (DISTINCT )?/
        if (!head.find()) throw new IllegalArgumentException("A paged NetSuite query must start with SELECT")
        StringBuilder selected = new StringBuilder()
        for (int i = 0; i < keys.size(); i++) selected.append(keys[i]).append(" AS ").append(i == 0 ? PAGE_KEY : PAGE_KEY_2).append(", ")
        String out = query.substring(0, head.end()) + selected + query.substring(head.end())
        List<String> conditions = []
        if (from != null) conditions.add("${keys[0]} >= ${from}".toString())
        if (from != null && below != null) conditions.add("${keys[0]} < ${below}".toString())
        if (last != null) conditions.add(keys.size() == 1 ? "${keys[0]} > ${last[0]}".toString() :
                "(${keys[0]} > ${last[0]} OR (${keys[0]} = ${last[0]} AND ${keys[1]} > ${last[1]}))".toString())
        if (conditions.isEmpty()) return out
        int at = out.lastIndexOf("ORDER BY ")
        String before = out.substring(0, at)
        return before + (before.endsWith(" ") ? "" : " ") + "AND " + conditions.join(" AND ") + " " + out.substring(at)
    }

    /**
     * DAR-BE-443. eachPage, but after the first page each page is bounded by an id range on the first page key (pagedQuery's from
     * and below). Prod probe 2026-12-02 (GORJANA, a month of sales lines): NetSuite takes ~12 s a page to filter a whole window on
     * a date column and 1-2 s for the same 1,000 lines inside an id range; Oracle: "batch large pulls by id range". The first page
     * (unbounded) finds where the window starts; each range is then sized by how many rows the last one held (about a page's
     * worth: wider across sparse ids, narrower in dense ones); keyset paging continues inside a range that holds more than a page;
     * the range that reaches past maxId is open above, so a row past the max read at the start (added during the read, or a
     * wrong max) is still read. The page ceiling counts pages that held rows. Without maxId it is eachPage. Answers the pages
     * read, empty ranges included.
     */
    static int eachPageInIdRanges(String query, int pageSize, int maxPages, Closure pageFetcher, Long maxId, Closure onPage) {
        if (maxId == null) return eachPage(query, pageSize, maxPages, pageFetcher, onPage)
        List<String> keys = pageKeys(query)
        List<String> last = null
        Long from = null
        Long below = null
        long width = 0L
        int inRange = 0
        int pages = 0
        // the ceiling counts pages that held rows: an empty range is a step across sparse ids, each four times wider, so they end
        int pagesWithRows = 0
        while (true) {
            Map page = (Map) pageFetcher.call(pagedQuery(query, keys, last, from, below), pageSize, 0)
            pages++
            List items = (List) (page?.get("items") ?: [])
            onPage.call(items)
            boolean more = page?.get("hasMore") == true
            if (more && items.isEmpty()) {
                throw new IllegalStateException("NetSuite answered an empty page and said more is coming, so the read has no row to continue after.")
            }
            if (!items.isEmpty()) last = pageKeyOf((Map) items.get(items.size() - 1), keys.size())
            inRange += items.size()
            if (!items.isEmpty()) pagesWithRows++
            if (from == null) {
                if (!more) return pages
                long first = Long.parseLong(pageKeyOf((Map) items.get(0), keys.size())[0])
                long lastId = Long.parseLong(last[0])
                width = Math.max(1L, (lastId - first + 1L) * 2L)
                from = lastId
                below = rangeEnd(from, width, maxId)
                inRange = 0
            } else if (!more) {
                if (below == null) return pages
                width = nextRangeWidth(width, inRange, pageSize)
                from = below
                below = rangeEnd(from, width, maxId)
                inRange = 0
            }
            // a hard bound on all requests too (empty ranges included): at most ~32 widening steps fit in a long's ids
            if (pagesWithRows >= maxPages || pages >= maxPages + MAX_EMPTY_RANGE_REQUESTS) throw pageCeiling(maxPages, pageSize)
        }
    }

    /** DAR-BE-443. Requests beyond the page ceiling allowed for empty ranges (each four times wider: log4 of a long's ids). */
    static final int MAX_EMPTY_RANGE_REQUESTS = 64

    /** DAR-BE-443. Where a range from `from` of `width` ends: null (open above) once it would reach past maxId, or past a long. */
    private static Long rangeEnd(long from, long width, long maxId) {
        if (width > maxId - from) return null
        return Long.valueOf(from + width)
    }

    /**
     * DAR-BE-443. The next range's width from the last one's: aimed at a page's worth of rows (target). It grows at most four
     * times (an empty range: four times), so a dense stretch after a sparse one costs one wide range at most; it narrows to the
     * aim at once, since a narrower range only costs requests. Never under one id.
     */
    static long nextRangeWidth(long width, int rowsInRange, int target) {
        long aimed = rowsInRange <= 0 ? Long.MAX_VALUE : (long) Math.min((double) Long.MAX_VALUE, Math.ceil(width * (double) target / (double) rowsInRange))
        long widest = width > Long.MAX_VALUE.intdiv(4L) ? Long.MAX_VALUE : width * 4L
        return Math.max(1L, Math.min(widest, aimed))
    }

    /**
     * DAR-BE-443. The highest id in `table`, which bounds the id ranges a read walks; null, with a warning, when NetSuite answers
     * no number (an aggregate sometimes comes back with no row) or refuses the ask, and the read then pages as before.
     */
    static Long readMaxId(String table, Closure pageFetcher, List<String> warnings) {
        requireIdentifier(table, "sliceTable")
        Object value = null
        try {
            Map page = (Map) pageFetcher.call("SELECT MAX(id) AS darpan_max_id FROM ${table}".toString(), 1, 0)
            List items = (List) (page?.get("items") ?: [])
            value = items ? ((Map) items.get(0))?.get("darpan_max_id") : null
        } catch (IllegalStateException e) {
            warnings.add("NetSuite refused the highest ${table} id (${e.message?.take(200)}), so this read ran without id ranges.".toString())
            return null
        }
        String text = value?.toString()?.trim()
        if (text ==~ /\d+/) return Long.valueOf(text)
        warnings.add("NetSuite gave no highest ${table} id, so this read ran without id ranges.".toString())
        return null
    }

    /** A row's page key: the digits a SuiteQL internal id is (it reaches the next query's text, so nothing else passes). */
    private static List<String> pageKeyOf(Map row, int parts) {
        List<String> key = []
        for (int i = 0; i < parts; i++) {
            String name = i == 0 ? PAGE_KEY : PAGE_KEY_2
            String value = row?.get(name)?.toString()?.trim()
            if (!(value ==~ /-?\d+/)) throw new IllegalStateException("A NetSuite row came back with ${name} ${value}, not an internal id".toString())
            key.add(value)
        }
        return key
    }

    /**
     * DAR-OPS-029 S41a (OC108). A read that still has more to come at its page ceiling fails: a partial read written as the
     * window's records would compare as a complete one (no hollow green), as NsLifecycleSnapshot and darpan's DataSourceRunner
     * (TOO_MANY_PAGES) already answer.
     */
    static IllegalStateException pageCeiling(int maxPages, int pageSize) {
        return new IllegalStateException(("The NetSuite read ran past ${maxPages} pages of ${pageSize} rows with more to come; " +
                "narrow the window.").toString())
    }

    /**
     * Streams one window to `writer` as {"records":[...],"metadata":{...}} — records first so pages
     * are appended as they arrive and the counts are written once at the end. That ordering is the
     * same contract the OMS and Shopify getters write, and it is what lets a large window stream
     * rather than accumulate in memory. Consumers read this document by KEY, never positionally.
     *
     * `pageFetcher` is injected rather than called directly so the paging and projection logic is
     * testable without a NetSuite account: it receives (query, limit, offset) and returns a Map with
     * `items` and `hasMore`. The query is each page's (eachPage: keyset, so offset is always 0).
     *
     * DAR-BE-318 (plan 3b-2b, Task 20): nothing is filtered here. A tenant's source filters and the unkeyed payment lines are
     * Keep, run once in Spark over this file (KeepPlanSupport, Ruling 3b2b-23): the extract service no longer declares the
     * connector's filter parameter, and the side file is Spark's. A conclusion lookup (`conclusionLookup` with lookup keys)
     * still leaves unkeyed lines out, as it always answered: no Keep follows a lookup (Ruling 3b2b-12).
     */
    /**
     * DAR-BE-431. The linked document types each link table holds for the spec's linked columns: nexttransactionlink for
     * LINKED, LINKED_RECORDS, LINKED_LOCATIONS and DEPOSIT_WHEN (a customer deposit), nexttransactionlinelink for LINE_LINKED.
     * Empty: no linked column.
     */
    static Map<String, Set<String>> linkedChangeTypes(Map<String, Object> spec) {
        Map<String, Set<String>> out = new LinkedHashMap<String, Set<String>>()
        Closure add = { String table, List<String> types -> out.computeIfAbsent(table, { new LinkedHashSet<String>() }).addAll(types) }
        ((List<Map<String, Object>>) (spec.get("fields") ?: [])).each { Map<String, Object> f ->
            String col = ((String) f.get("sourceColumn") ?: "").trim()
            def m
            if ((m = LINKED.matcher(col)).matches()) add(LINK_TABLE, m.group(1).split(",").collect { it.trim() })
            else if ((m = LINKED_RECORDS.matcher(col)).matches()) add(LINK_TABLE, [m.group(1)])
            else if ((m = LINKED_LOCATIONS.matcher(col)).matches()) add(LINK_TABLE, [m.group(1)])
            else if (DEPOSIT_WHEN.matcher(col).matches()) add(LINK_TABLE, ["CustDep"])
            else if ((m = LINE_LINKED.matcher(col)).matches()) add(LINE_LINK_TABLE, [m.group(1)])
        }
        return out
    }

    /**
     * DAR-BE-431. One query per link table: the window's records (the spec's record type, its dateColumn) that a linked
     * document of those types follows whose header or any line changed since changedFrom. Both stamps: a customer deposit
     * applied moves only its line stamp, an invoice applied its header (gorjana 2026-12-09). Paged by l.previousdoc.
     */
    static List<String> linkedChangedQueries(Map<String, Object> spec, String fromDate, String toDate) {
        requireIsoDate(fromDate, "fromDate")
        requireIsoDate(toDate, "toDate")
        String from = "TO_DATE('${spec.get('changedFrom')}', 'YYYY-MM-DD')"
        String dateColumn = (String) spec.get("dateColumn")
        return linkedChangeTypes(spec).collect { String table, Set<String> types ->
            ("SELECT DISTINCT l.previousdoc AS id FROM ${table} l JOIN transaction c ON c.id = l.nextdoc " +
                    "JOIN transaction p ON p.id = l.previousdoc WHERE c.type IN (${types.collect { "'${it}'" }.join(', ')}) " +
                    "AND (c.lastmodifieddate >= ${from} OR c.id IN (SELECT cl.transaction FROM transactionline cl " +
                    "WHERE cl.linelastmodifieddate >= ${from})) AND p.type = '${spec.get('recordType')}' " +
                    "AND p.${dateColumn} >= TO_DATE('${fromDate}', 'YYYY-MM-DD') AND p.${dateColumn} < TO_DATE('${toDate}', 'YYYY-MM-DD') " +
                    "ORDER BY l.previousdoc").toString()
        }
    }

    /**
     * DAR-BE-431. Before an audit's read by change of a query with linked columns: the orders whose linked documents changed
     * (linkedChangedQueries). Up to MAX_LOOKUP_KEYS join the change read (spec.linkedChangedIds); more are answered as batches
     * of MAX_LOOKUP_KEYS to read beside it; more than MAX_LINKED_CHANGED_BATCHES batches is refused, and darpan reads the
     * whole window. Any other read: no batch, the spec untouched.
     */
    private static List<List<String>> readLinkedChanges(Map<String, Object> spec, String fromDate, String toDate, int pageSize,
                                                        int maxPages, Closure pageFetcher) {
        if (!spec.get("changedFrom") || !linkedChangeTypes(spec)) return []
        Set<Long> ids = new TreeSet<Long>()
        linkedChangedQueries(spec, fromDate, toDate).each { String query ->
            eachPage(query, pageSize, maxPages, pageFetcher) { List items ->
                items.each { Object row ->
                    String id = text(((Map) row).get("id"))
                    if (!(id ==~ /[0-9]{1,20}/)) throw new IllegalStateException("NetSuite answered a linked order id that is not an internal id: ${id}")
                    ids.add(id as Long)
                }
            }
        }
        List<String> all = ids.collect { it.toString() }
        spec.put("linkedChangedCount", all.size())
        if (all.size() <= MAX_LOOKUP_KEYS) {
            if (all) spec.put("linkedChangedIds", all)
            return []
        }
        List<List<String>> batches = all.collate(MAX_LOOKUP_KEYS)
        if (batches.size() > MAX_LINKED_CHANGED_BATCHES) {
            throw new IllegalArgumentException(("${CHANGED_READ_REFUSED}: linked records changed on ${all.size()} orders of NetSuite " +
                    "query ${spec.get('nsSuiteQlSourceQueryId')}, more than the ${MAX_LINKED_CHANGED_BATCHES * MAX_LOOKUP_KEYS} a read by change " +
                    "takes").toString())
        }
        return batches
    }

    static Map<String, Object> streamOrdersToWriter(Writer writer, Map<String, Object> options, Closure pageFetcher) {
        Map<String, Object> spec = (Map<String, Object>) options.get("spec")
        if (spec == null) throw new IllegalArgumentException("a NsSuiteQlSourceQuery spec is required")
        String fromDate = (String) options.get("fromDate")
        String toDate = (String) options.get("toDate")
        int pageSize = normalizePageSize((Integer) options.get("pageSize"))
        int maxPages = options.get("maxPages") != null ? ((Number) options.get("maxPages")).intValue() : DEFAULT_MAX_PAGES
        List<String> keepFields = normalizeKeepFields(options.get("keepFields"))
        Closure pageEnricher = (Closure) options.get("pageEnricher")

        // The day the run is taken, for the time-sensitive branches. Supplied by the caller rather
        // than read here from the clock: a query built from a hidden "now" is not reproducible, and
        // the same run replayed for an audit would quietly answer a different question.
        String asOfDate = (String) options.get("asOfDate")
        // DAR-BE-431: the orders whose linked documents changed, before the change read is built (it may name them)
        List<List<String>> linkedBatches = readLinkedChanges(spec, fromDate, toDate, pageSize, maxPages, pageFetcher)
        String query = buildRecordsQuery(spec, fromDate, toDate, asOfDate)
        List<String> warnings = []
        int recordCount = 0
        boolean salesLines = spec.get("queryTemplate") == TEMPLATE_SALES_LINES
        // A conclusion lookup compares nothing, so no Spark Keep follows it: it answers without the unkeyed lines, as before.
        boolean leaveOutUnkeyed = salesLines && spec.get("lookupKeys") && options.get("conclusionLookup") == true
        // DAR-BE-157: ACTIVE_ITEMS reads the items NetSuite used for HotWax first; each item row is then live Y or N.
        Set<String> usedItems = spec.get("queryTemplate") == TEMPLATE_ACTIVE_ITEMS ? readUsedItems(spec, asOfDate, pageSize, maxPages, pageFetcher) : null
        // DAR-BE-443: a window read walks id ranges of its table (sliceTable, sent by the extract for a live read); a read by key
        // names its records, so it has nothing to scan.
        String sliceTable = (String) options.get("sliceTable")
        Long maxId = sliceTable && !spec.get("lookupKeys") ? readMaxId(sliceTable, pageFetcher, warnings) : null
        writer.write('{"records":[')
        Closure onPage = { List items ->
            List<Map<String, Object>> mapped = items.collect { Object rawRow ->
                Map<String, Object> row = (Map<String, Object>) rawRow
                if (usedItems != null) {
                    row = new LinkedHashMap<String, Object>(row)
                    row.put("live", usedItems.contains(String.valueOf(row.get("id"))) || isNewItem(row.get("created"), asOfDate) ? "Y" : "N")
                }
                mapRowToRecord(spec, row) } as List<Map<String, Object>>
            // DAR-BE-111. A page at a time, before writing, so a Keep rule or a conclusion can read what it adds (the HotWax
            // status). It throws rather than leave records half answered.
            if (pageEnricher != null && mapped) pageEnricher.call(mapped)
            for (Map<String, Object> record : mapped) {
                // DAR-UI-099: a SALES_LINES line with no HotWax line id (a payment) is context for its order only. SuiteQL
                // leaves a null column out of the row, so an absent id is the same as a blank one.
                boolean unkeyed = salesLines && !record.get("orderLineId")?.toString()?.trim()
                if (unkeyed && leaveOutUnkeyed) continue
                if (keepFields != null) record = project(record, keepFields)
                // After the projection, always, so a narrowed read still carries what the Keep line reads.
                if (unkeyed) record.put(UNKEYED_LINE_FIELD, "Y")
                if (recordCount > 0) writer.write(',')
                writer.write(JsonOutput.toJson(record))
                recordCount++
            }
        }
        int pageCount = eachPageInIdRanges(query, pageSize, maxPages, pageFetcher, maxId, onPage)
        // DAR-BE-431: each batch of linked-changed orders the change read did not hold, written after it, each record once
        linkedBatches.each { List<String> batch ->
            Map<String, Object> batchSpec = new LinkedHashMap<String, Object>(spec)
            batchSpec.put("linkedBatchIds", batch)
            pageCount += eachPage(buildRecordsQuery(batchSpec, fromDate, toDate, asOfDate), pageSize, maxPages, pageFetcher, onPage)
        }
        writer.write('],"metadata":')
        Map<String, Object> metadata = [
                source       : "NETSUITE_SUITEQL",
                recordType   : spec.get("recordType"),
                query        : query,
                windowFrom   : fromDate,
                windowThru   : toDate,
                pageSize     : pageSize,
                pageCount    : pageCount,
                recordCount  : recordCount,
                warnings     : warnings,
        ] as Map<String, Object>
        // DAR-BE-443: read in id ranges up to this id (absent: paged as before)
        if (maxId != null) metadata.idRangesTo = maxId
        // DAR-BE-318: a dataset's daily read, by what changed since windowFrom, with no end
        if (spec.get("changedSince")) metadata.changedSince = true
        // DAR-BE-320: an audit's read of the window's records that changed since this day
        if (spec.get("changedFrom")) {
            metadata.changedFrom = spec.get("changedFrom")
            if (spec.get("liveLineStates")) metadata.liveLineStates = spec.get("liveLineStates")
            if (spec.get("changedOrderIds") != null) metadata.changedOrderCount = ((List) spec.get("changedOrderIds")).size()
            // DAR-BE-431: the orders read again because a linked document changed, and the batches read beside the change read
            if (spec.get("linkedChangedCount") != null) {
                metadata.linkedChangedOrderCount = spec.get("linkedChangedCount")
                metadata.linkedBatchCount = linkedBatches.size()
            }
        }
        writer.write(JsonOutput.toJson(metadata))
        writer.write('}')
        writer.flush()

        return [
                recordCount  : recordCount,
                pageCount    : pageCount,
                dataAvailable: recordCount > 0,
                warnings     : warnings,
        ] as Map<String, Object>
    }

    private static List<String> normalizeKeepFields(Object raw) {
        if (!(raw instanceof List)) return null
        List<String> fields = ((List) raw).collect { it?.toString()?.trim() }.findAll { it } as List<String>
        return fields ? fields : null
    }

    private static Map<String, Object> project(Map<String, Object> record, List<String> keepFields) {
        Map<String, Object> out = [:]
        for (String f : keepFields) if (record.containsKey(f)) out.put(f, record.get(f))
        return out
    }

    /**
     * Normalises a window bound to the yyyy-MM-dd SuiteQL needs. Dispatch may hand this through as a
     * Timestamp, ISO-8601 text, SQL timestamp text or epoch millis depending on the caller.
     *
     * TIMEZONE: the date is taken in UTC, while NetSuite's trandate is stored in the ACCOUNT's
     * timezone. For a day-aligned window the two agree; for an account far from UTC the boundary day
     * can differ by one, so windows should be day-aligned and given a day of slack rather than
     * treated as exact. Narrowing this properly needs the account timezone, which NetSuite does not
     * expose on the auth profile.
     *
     * An unparseable bound throws rather than defaulting: a silently substituted window would run
     * against a period nobody asked for and report the result as authoritative.
     */
    static String toSuiteQlDate(Object value) {
        if (value == null) throw new IllegalArgumentException("window bound is required")

        // A genuine INSTANT (epoch millis, or a Date that is not a wall-clock Timestamp) has no
        // wall-clock meaning of its own, so it is read in UTC.
        if (value instanceof Number) {
            return LocalDate.ofInstant(Instant.ofEpochMilli(((Number) value).longValue()), ZoneOffset.UTC).toString()
        }
        // java.sql.Timestamp is a WALL-CLOCK value: Timestamp.valueOf("2026-08-01 00:00:00") means
        // midnight as written, not an instant. Pushing it through a zone moves the window boundary by
        // a day for any operator east or west of UTC, which is exactly how a window silently starts
        // reporting the wrong day's orders as missing.
        if (value instanceof java.sql.Timestamp) {
            return ((java.sql.Timestamp) value).toLocalDateTime().toLocalDate().toString()
        }
        if (value instanceof java.util.Date) {
            return LocalDate.ofInstant(Instant.ofEpochMilli(((java.util.Date) value).getTime()), ZoneOffset.UTC).toString()
        }

        String raw = value.toString().trim()
        if (!raw) throw new IllegalArgumentException("window bound is required")
        if (raw ==~ /\d{4}-\d{2}-\d{2}/) return raw
        // Zone-bearing text is an instant; zone-less text is wall clock. Try the zoned form first so
        // an explicit Z or offset is honoured, then fall back to reading the date as written.
        try {
            return LocalDate.ofInstant(OffsetDateTime.parse(raw).toInstant(), ZoneOffset.UTC).toString()
        } catch (Exception ignored) { }
        try {
            return LocalDateTime.parse(raw).toLocalDate().toString()
        } catch (Exception ignored) { }
        try {
            return java.sql.Timestamp.valueOf(raw).toLocalDateTime().toLocalDate().toString()
        } catch (Exception ignored) { }
        throw new IllegalArgumentException("Cannot read '${raw}' as a window bound; expected yyyy-MM-dd, " +
                "ISO-8601, a SQL timestamp or epoch millis")
    }

    static int normalizePageSize(Integer requested) {
        if (requested == null || requested <= 0) return MAX_PAGE_SIZE
        return Math.min(requested.intValue(), MAX_PAGE_SIZE)
    }
}
