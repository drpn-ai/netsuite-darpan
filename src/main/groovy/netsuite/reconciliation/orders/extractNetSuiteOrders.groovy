import darpan.facade.common.DataManagerSupport
import darpan.facade.common.SharedConfigAccessSupport
import darpan.facade.common.TenantAccessSupport
import darpan.facade.reconciliation.RunObservability
import darpan.peak.NetSuiteReadGate
import darpan.reconciliation.core.RunSnapshotScope
import groovy.json.JsonSlurper
import netsuite.facade.NsSuiteQlClient
import netsuite.reconciliation.inventory.NsTokenCache
import netsuite.reconciliation.orders.NsLifecycleSnapshot
import netsuite.reconciliation.orders.NsShipGroupCountSupport
import netsuite.reconciliation.orders.NsSuiteQlOrderSupport
import netsuite.reconciliation.orders.NsSuiteQlPageRetry

import java.net.http.HttpResponse

// Service edge for extract#NetSuiteOrders (DAR-BE-032).
//
// Deliberately mirrors extractOmsReconciliationOrders.groovy step for step — same tenant gate, same
// output location, same atomic .partial move, same progress heartbeat — so the automation edge and
// the on-disk {records, metadata} contract stay identical across connectors. Everything that varies
// lives in NsSuiteQlOrderSupport (query, mapping, paging) and NsSuiteQlClient (token and request, on
// NsOAuthTokenMinter), not here, and both are unit-tested without a NetSuite account.

String queryIdValue = nsSuiteQlSourceQueryId?.toString()?.trim()
String companyUserGroupIdValue = companyUserGroupId?.toString()?.trim()
warnings = []
errors = []
requestMetadata = [:]
dataAvailable = false
// DAR-BE-455: today's HotWax open-order snapshot, answered only by a read that finished (takeChangeMark)
changeMark = null
recordCount = 0

if (!queryIdValue) {
    errors = ["NetSuite SuiteQL source query ID is required."]
    return
}

// DAR-BE-044: the per-side query row is what says WHICH NetSuite population this side enumerates.
// It is owned by a tenant outright (unlike the credential below, which is a shareable config), so it
// is gated the way extractDatabaseRecords gates DatabaseSourceQuery -- the same shape, because it is
// the same kind of object.
def queryRow = ec.entity.find("darpan.reconciliation.NsSuiteQlSourceQuery")
        .condition("nsSuiteQlSourceQueryId", queryIdValue)
        .disableAuthz().useCache(false).one()

if (companyUserGroupIdValue) {
    if (queryRow?.companyUserGroupId?.toString()?.trim() != companyUserGroupIdValue) {
        errors = ["NetSuite SuiteQL source query ${queryIdValue} not found.".toString()]
        return
    }
} else {
    TenantAccessSupport.requireTenantRecordAccess(
            ec, queryRow,
            "NetSuite SuiteQL source query ${queryIdValue} not found.".toString())
    if (ec.message.hasError()) {
        errors = new ArrayList<String>(ec.message.getErrors())
        return
    }
}
if ((queryRow.isActive ?: "Y").toString().equalsIgnoreCase("N")) {
    errors = ["NetSuite SuiteQL source query ${queryIdValue} is inactive.".toString()]
    return
}

String authConfigIdValue = queryRow.nsAuthConfigId?.toString()?.trim()
if (!authConfigIdValue) {
    errors = ["NetSuite SuiteQL source query ${queryIdValue} has no auth config.".toString()]
    return
}

def authConfig = ec.entity.find("darpan.reconciliation.NsAuthConfig")
        .condition("nsAuthConfigId", authConfigIdValue)
        .useCache(false)
        .one()

// Same gate the OMS getters use, against the NsAuthConfig shared-config type: a trusted automation
// tenant is checked directly, an interactive run against the session's active tenant. A missing or
// unusable config reports "not found" rather than "forbidden" so the error cannot be used to probe
// which config ids exist in other tenants.
//
// The CREDENTIAL keeps the shared-config gate rather than the query row's ownership gate, because an
// NsAuthConfig is legitimately shareable across tenants by grant; collapsing the two would quietly
// revoke that sharing.
boolean usable = companyUserGroupIdValue
        ? SharedConfigAccessSupport.canTenantUseConfig(ec,
                SharedConfigAccessSupport.CONFIG_TYPE_NS_AUTH, authConfig, companyUserGroupIdValue)
        : SharedConfigAccessSupport.canActiveTenantUseConfig(ec,
                SharedConfigAccessSupport.CONFIG_TYPE_NS_AUTH, authConfig)
if (!usable) {
    errors = ["NetSuite auth config ${authConfigIdValue} not found.".toString()]
    return
}
if ((authConfig.isActive ?: "Y").toString().equalsIgnoreCase("N")) {
    errors = ["NetSuite auth config ${authConfigIdValue} is inactive.".toString()]
    return
}

List<Map<String, Object>> queryFieldRows = ec.entity.find("darpan.reconciliation.NsSuiteQlSourceQueryField")
        .condition("nsSuiteQlSourceQueryId", queryIdValue)
        .disableAuthz().useCache(false).list()
        .collect { [recordFieldName  : it.recordFieldName, sourceColumn: it.sourceColumn,
                    sourceColumnAlias: it.sourceColumnAlias, sequenceNum: it.sequenceNum] as Map<String, Object> }

String fromDate, thruDate, suiteQlUrl, asOfDateValue
// DAR-BE-320: what an audit's read by change asked HotWax (count, calls); null on every other read
Map hotwaxChangedOrders = null
boolean unwindowed = queryRow.queryTemplate?.toString()?.trim()?.toUpperCase() == NsSuiteQlOrderSupport.TEMPLATE_ACTIVE_ITEMS
Map<String, Object> querySpec
try {
    // Today, in the tenant's zone rather than the JVM's — the same lesson DAR-BE-057 taught about the
    // window bounds: a calendar day derived in the wrong zone is off by one for anyone east of UTC.
    asOfDateValue = java.time.LocalDate.now(
            java.time.ZoneId.of(darpan.facade.common.TenantAccessSupport.resolveActiveTenantTimeZone(ec) as String)
    ).toString()
    // DAR-BE-118 / DAR-BE-119: a read by key names its records, so it has no window. DAR-BE-157: nor does a whole-catalogue
    // template, which reads every item whatever the run's window says.
    // DAR-BE-156: an audit re-check keeps its window as well (lookupWithinWindow).
    if ((!lookupKeys || lookupWithinWindow) && !unwindowed) {
        fromDate = NsSuiteQlOrderSupport.toSuiteQlDate(windowStart)
        thruDate = NsSuiteQlOrderSupport.toSuiteQlDate(windowEnd)
    }
    suiteQlUrl = NsSuiteQlOrderSupport.suiteQlUrlFromTokenUrl(authConfig.tokenUrl?.toString())
    // Validates every configured fragment BEFORE it can reach the interpolated query text.
    querySpec = NsSuiteQlOrderSupport.normalizeSpec(
            // EVERY configured field must be listed here. This map is named rather than the row passed
            // wholesale, so a field added to NsSuiteQlSourceQuery and not added here is SILENTLY IGNORED
            // — an operator would set queryTemplate=LINKED_CHILD_ABSENT and get a plain windowed extract
            // that reports every order as a finding (DAR-BE-053).
            [nsSuiteQlSourceQueryId: queryIdValue, recordType: queryRow.recordType,
             fromTable             : queryRow.fromTable, dateColumn: queryRow.dateColumn,
             joinKeyFieldName      : queryRow.joinKeyFieldName, originFieldName: queryRow.originFieldName,
             queryTemplate         : queryRow.queryTemplate,
             absentChildRecordType : queryRow.absentChildRecordType,
             presentChildRecordType: queryRow.presentChildRecordType,
             requireFulfillableOpenLine: queryRow.requireFulfillableOpenLine,
             requireOverdueShipDate: queryRow.requireOverdueShipDate,
             pendingStates         : queryRow.pendingStates,
             statesExpectingShipment: queryRow.statesExpectingShipment,
             statesExpectingInvoice: queryRow.statesExpectingInvoice,
             disallowedStates      : queryRow.disallowedStates,
             requireParentRecordType: queryRow.requireParentRecordType,
             amountColumn          : queryRow.amountColumn,
             minAmount             : queryRow.minAmount,
             overdueExcludedShipMethods: queryRow.overdueExcludedShipMethods,
             // Guarded: EntityValue.get THROWS on a field the entity does not declare, and a
             // deployment whose entity predates lineKeyColumn must keep running every other check.
             lineKeyColumn         : queryRow.isField("lineKeyColumn") ? queryRow.get("lineKeyColumn") : null,
             // DAR-BE-157. ACTIVE_ITEMS: which order types make an item used; guarded the same way.
             usedTransactionTypes  : queryRow.isField("usedTransactionTypes") ? queryRow.get("usedTransactionTypes") : null,
             // DAR-UI-050. A lifecycle stage's exceptions; guarded the same way for an entity that predates them.
             waiveRules            : queryRow.isField("waiveRules") ? queryRow.get("waiveRules") : null,
             // DAR-UI-050. A written finding's conditions.
             matchRules            : queryRow.isField("matchRules") ? queryRow.get("matchRules") : null,
             // DAR-BE-073. How the stages this query asks about are reached, when not by link.
             stageReach            : queryRow.isField("stageReach") ? queryRow.get("stageReach") : null,
             // DAR-BE-111. Each record's HotWax status: the OMS config to ask and the field naming the order there.
             omsStatusConfigId     : queryRow.isField("omsStatusConfigId") ? queryRow.get("omsStatusConfigId") : null,
             omsStatusKeyField     : queryRow.isField("omsStatusKeyField") ? queryRow.get("omsStatusKeyField") : null,
             // DAR-BE-190. With the field naming the HotWax item too, each record gets its item's status instead.
             omsStatusLineKeyField : queryRow.isField("omsStatusLineKeyField") ? queryRow.get("omsStatusLineKeyField") : null,
             // DAR-BE-245. With the field holding the order's fulfillments by location, its HotWax shipments are counted (DAR-BE-329).
             omsShipGroupsField    : queryRow.isField("omsShipGroupsField") ? queryRow.get("omsShipGroupsField") : null,
             // DAR-BE-320. What may move a record of an audit's read by change while no NetSuite stamp does.
             omsChangedStatusIds   : queryRow.isField("omsChangedStatusIds") ? queryRow.get("omsChangedStatusIds") : null,
             liveLineStates        : queryRow.isField("liveLineStates") ? queryRow.get("liveLineStates") : null],
            queryFieldRows)
    if (lookupKeys) {
        querySpec.lookupKeyField = lookupKeyField
        querySpec.lookupKeys = NsSuiteQlOrderSupport.lookupKeyList(lookupKeys, querySpec)
        querySpec.lookupWithinWindow = lookupWithinWindow == true
    }
    // DAR-BE-318 plan 3b-1. A dataset's read: on the query's dateColumn (full, ending the day after the one sent, so today is
    // in it) or by what changed (darpanStamp, no end), each record stamped. Neither parameter: the spec and the window are
    // untouched. Another window field, or a template that cannot be kept, is refused here, before any request.
    NsSuiteQlOrderSupport.applyReadMode(querySpec, windowFieldName, datasetRead)
    // DAR-BE-320. An audit's read of the window's records that changed since its recent read started; refused here, before
    // any request, for a query whose records can change while neither NetSuite stamp moves.
    NsSuiteQlOrderSupport.applyChangedSince(querySpec, changedSince)
    // DAR-BE-320 / DAR-BE-455. A query enriched with HotWax item statuses (omsChangedStatusIds) asks HotWax before the query
    // is built, under the query row's own tenant like the status read: a read by change also reads the orders HotWax's
    // open-order snapshots say changed since the basis read (changeMarkSince; none, or a basis HotWax cannot use: refused,
    // darpan reads the whole window), and with takeChangeMark the read answers today's snapshot as changeMark. Any other
    // failed ask fails the read. HotWax's message errors move into its answer, so this read's errors say what happened
    // (the extract would not have run with an error already on the message facade).
    Map hotwaxAnswer = NsSuiteQlOrderSupport.askHotWaxForChanges(querySpec, changedSince, changeMarkSince, takeChangeMark, changeMarkFromDate,
            queryRow.companyUserGroupId, { String serviceName, Map parameters ->
        Map result = ec.service.sync().name(serviceName).parameters(parameters).disableAuthz().call()
        if (ec.message.hasError()) {
            // a parameter HotWax refuses is a validation error, not an error: both say why
            List messages = new ArrayList(ec.message.errors ?: []) + (ec.message.validationErrors ?: []).collect { it.toStringPretty() }
            if (!(result?.errors)) result = ((result ?: [:]) as Map) + [errors: messages]
            ec.message.clearErrors()
        }
        return result
    } as Closure<Map>)
    changeMark = hotwaxAnswer.changeMark
    hotwaxChangedOrders = (Map) hotwaxAnswer.hotwaxChangedOrders
    thruDate = NsSuiteQlOrderSupport.readThruDate(querySpec, thruDate)
} catch (IllegalArgumentException | IllegalStateException e) {
    errors = [e.message]
    changeMark = null
    return
}

String tokenUrl = authConfig.tokenUrl?.toString()?.trim()
String authCacheKey = authConfigIdValue
// The shared token path (NsSuiteQlClient): mints, caches under the auth config's id, and names the usual cause of a refusal.
Closure<String> mintToken = { -> NsSuiteQlClient.mintToken(authConfig, tokenUrl, NsSuiteQlClient.DEFAULT_TOKEN_TIMEOUT) }

String timestamp = DataManagerSupport.formatRunTimestamp(ec)
String outputBaseLocation = outputLocation ?: DataManagerSupport.resolveReconciliationRunLocation(
        ec, automationExecutionId ?: queryIdValue, timestamp)
File outputDirectory = DataManagerSupport.resolveDirectoryFile(ec, outputBaseLocation, true)
File workFile = outputDirectory != null
        ? File.createTempFile("netsuite-orders-extract-", ".partial", outputDirectory)
        : File.createTempFile("netsuite-orders-extract-", ".partial")

// DAR-OPS-029 S99-074: the one throttled page heartbeat, shared with the HotWax extracts; null without a run id.
Closure progressListener = RunObservability.throttledProgressListener(ec, reconciliationRunResultId, progressStageCode, expectedRecordCount)

// One page of SuiteQL, live. DAR-BE-056: a page that times out, drops its connection or meets a gateway 429/5xx is
// retried on its own (NsSuiteQlPageRetry) instead of aborting the extraction; each retry is a warning, and each
// page's time is kept so a month-scale run shows what the timeout must cover.
long cumulative = 0L
List<String> pageRetryWarnings = []
List<Long> pageMillis = []
// DAR-BE-328: in a peak period that says "NetSuite one at a time", this tenant's NetSuite requests take turns. The turn is
// taken for ONE page (its token, its retries, its one 401 re-mint) and let go before the page is mapped, enriched from
// HotWax or written, so another of the tenant's NetSuite reads gets in between this read's pages and nothing that is not
// a NetSuite request holds the turn. Keyed on the NetSuite account's owner (the auth config's tenant), as the agent
// query keys it, so both gates count one account's reads together whichever tenant's query row reads through it.
String netsuiteTenant = authConfig.companyUserGroupId?.toString()
Closure livePage = { String query, int limit, int offset ->
    HttpResponse<String> resp
    NetSuiteReadGate.Turn netsuiteTurn = NetSuiteReadGate.enter(ec, netsuiteTenant)
    // After the turn: a page's time is what the request timeout must cover, not the wait for the turn.
    long pageStartedAt = System.currentTimeMillis()
    try {
        String token = NsTokenCache.getValidAccessToken(authCacheKey, tokenUrl) ?: mintToken()
        // DAR-OPS-029 S41a (OC109): the query names the page (keyset paging; offset is always 0)
        resp = NsSuiteQlPageRetry.send({ -> NsSuiteQlClient.sendQuery(suiteQlUrl, token, query, limit, offset, NsSuiteQlPageRetry.REQUEST_TIMEOUT) },
                query, pageRetryWarnings)
        if (resp.statusCode() == 401) {
            // Token revoked or rotated NetSuite-side. Evict so the next mint is fresh,
            // then retry ONCE — a second 401 is a real credential problem, not a race.
            NsTokenCache.evict(authCacheKey)
            String freshToken = mintToken()
            resp = NsSuiteQlPageRetry.send({ -> NsSuiteQlClient.sendQuery(suiteQlUrl, freshToken, query, limit, offset, NsSuiteQlPageRetry.REQUEST_TIMEOUT) },
                    query, pageRetryWarnings)
        }
    } finally {
        netsuiteTurn.close()
    }
    pageMillis.add(System.currentTimeMillis() - pageStartedAt)
    if (resp.statusCode() != 200) {
        throw new IllegalStateException("NetSuite SuiteQL returned ${resp.statusCode()}: " +
                "${resp.body()?.take(500)}")
    }
    Map parsed = new JsonSlurper().parseText(resp.body()) as Map

    if (progressListener != null) {
        cumulative += ((List) (parsed.items ?: [])).size()
        progressListener.call(cumulative)
    }
    return [items: (parsed.items ?: []), hasMore: parsed.hasMore == true]
}

try {
    // DAR-BE-073. Inside a run's walk, a lifecycle question is answered from one read of its window (NsLifecycleSnapshot)
    // when it can be answered exactly; the first such question reads it, the rest only read the ids of the conditions
    // they add. Anything else, and every run outside a walk, reads live.
    Map<String, Closure> served = null
    RunSnapshotScope runScope = RunSnapshotScope.current()
    if (runScope != null && !querySpec.lookupKeys && NsLifecycleSnapshot.canAnswer(querySpec)) {
        String snapshotKey = NsLifecycleSnapshot.keyFor(querySpec, fromDate, thruDate,
                "${authConfigIdValue}|${queryRow.companyUserGroupId}".toString())
        NsLifecycleSnapshot snapshot = (NsLifecycleSnapshot) runScope.get(snapshotKey)
        if (snapshot == null) {
            snapshot = NsLifecycleSnapshot.read(querySpec, fromDate, thruDate, runScope.dir, livePage)
            NsLifecycleSnapshot read = snapshot
            runScope.put(snapshotKey, snapshot) { -> read.discard() }
            ec.logger.info("lifecycle snapshot read ${snapshot.baseCount} ${querySpec.recordType} records ${fromDate}..${thruDate} " +
                    "in ${snapshot.readMillis}ms for query ${queryIdValue}")
        }
        if (snapshot.covers(querySpec)) {
            long before = System.currentTimeMillis()
            Closure<Boolean> admits = snapshot.admits(querySpec, livePage)
            served = snapshot.serve(admits)
            ec.logger.info("lifecycle snapshot answers query ${queryIdValue} (${querySpec.queryTemplate}); conditions " +
                    "${snapshot.conditionCounts} ready in ${System.currentTimeMillis() - before}ms")
        } else {
            ec.logger.info("lifecycle snapshot does not hold every column query ${queryIdValue} selects; reading it live")
        }
    }

    // DAR-BE-111. With an OMS config on the query row, every record naming an OMS order gets that order's HotWax
    // statusId as omsStatusId, NOT_IN_OMS when HotWax has no such order. Asked by id, a page at a time, under the query
    // row's own tenant (the trusted run owner); a lookup that fails fails the extract rather than call orders missing.
    Closure omsStatusEnricher = null
    // DAR-BE-190. With omsStatusLineKeyField, each record names a HotWax ITEM too and gets that item's statusId as
    // omsItemStatusId: NOT_IN_OMS when HotWax returned no item of the order, NO_SUCH_ITEM when the order has others but
    // not this one. One items read per page (withItems), in place of the orders read.
    if (querySpec.omsStatusConfigId) {
        String keyField = querySpec.omsStatusKeyField as String
        String lineKeyField = querySpec.omsStatusLineKeyField as String
        String shipGroupsField = querySpec.omsShipGroupsField as String
        // DAR-BE-294: where the asked orders' ship groups ship from, and how; "orderId|group" -> [facilityId, externalId,
        // shipmentMethodTypeId]. The same tenant pin as the status read (the query row's companyUserGroupId).
        Closure<Map> shipGroupFacilities = { List<String> orderIds ->
            Map facilities = ec.service.sync().name("reconciliation.HotWaxOmsExtractionServices.lookup#HotWaxOmsOrderStatuses")
                    .parameters([omsRestSourceConfigId: querySpec.omsStatusConfigId, orderIds: orderIds, withShipGroupFacilities: true,
                                 companyUserGroupId   : queryRow.companyUserGroupId]).disableAuthz().call()
            if (!(facilities?.ok)) {
                throw new IllegalStateException("HotWax ship group lookup failed: ${(facilities?.errors ?: ec.message.errors) as List}")
            }
            return (Map) facilities.shipGroupFacilityByKey
        }
        omsStatusEnricher = { List<Map<String, Object>> records ->
            List<String> ids = records.collect { it.get(keyField)?.toString()?.trim() }.findAll { it }.unique()
            if (!ids) return
            Map looked = ec.service.sync().name("reconciliation.HotWaxOmsExtractionServices.lookup#HotWaxOmsOrderStatuses")
                    .parameters([omsRestSourceConfigId: querySpec.omsStatusConfigId, orderIds: ids,
                                 withItems: lineKeyField as boolean, withShipments: shipGroupsField as boolean,
                                 companyUserGroupId   : queryRow.companyUserGroupId]).disableAuthz().call()
            if (!(looked?.ok)) {
                throw new IllegalStateException("HotWax order status lookup failed: ${(looked?.errors ?: ec.message.errors) as List}")
            }
            // DAR-BE-245/329. Each order's shipped HotWax shipments against its NetSuite fulfillments, per location.
            if (shipGroupsField) {
                Set<String> missing = new HashSet<String>((looked.missingIds ?: []) as List<String>)
                Map shipmentsByOrderId = (Map) looked.shipmentsByOrderId ?: [:]
                records.each { Map<String, Object> record ->
                    String id = record.get(keyField)?.toString()?.trim()
                    if (!id) return
                    record.putAll(NsShipGroupCountSupport.check((List) record.get(shipGroupsField), (List) shipmentsByOrderId.get(id),
                            missing.contains(id)))
                }
                return
            }
            if (lineKeyField) {
                Map itemStatusByKey = (Map) looked.itemStatusByKey
                Set<String> missing = new HashSet<String>((looked.missingIds ?: []) as List<String>)
                records.each { Map<String, Object> record ->
                    String id = record.get(keyField)?.toString()?.trim()
                    String seq = record.get(lineKeyField)?.toString()?.trim()
                    if (!id || !seq) return
                    record.put("omsItemStatusId", missing.contains(id) ? "NOT_IN_OMS" : (itemStatusByKey.get("${id}|${seq}".toString()) ?: "NO_SUCH_ITEM"))
                }
                // DAR-BE-294. An approved line is judged by its own ship group: where HotWax holds it (omsItemFacilityId)
                // and how it ships (omsItemShipmentMethodTypeId). Asked only of the orders with an approved line.
                List<Map<String, Object>> approved = records.findAll { it.get("omsItemStatusId") == "ITEM_APPROVED" }
                List<String> approvedIds = approved.collect { it.get(keyField).toString().trim() }.unique()
                if (approvedIds) {
                    Map facilityByKey = shipGroupFacilities(approvedIds)
                    approved.each { Map<String, Object> record ->
                        record.putAll(NsShipGroupCountSupport.lineShipGroup(record.get(keyField).toString().trim(),
                                record.get(lineKeyField).toString().trim(), (Map) looked.itemShipGroupByKey, facilityByKey))
                    }
                }
                return
            }
            Map statusByOrderId = (Map) looked.statusByOrderId
            records.each { Map<String, Object> record ->
                String id = record.get(keyField)?.toString()?.trim()
                if (id) record.put("omsStatusId", statusByOrderId.get(id) ?: "NOT_IN_OMS")
            }
        }
    }

    Map extraction = null
    try {
        workFile.withWriter("UTF-8") { Writer writer ->
            extraction = NsSuiteQlOrderSupport.streamOrdersToWriter(writer,
                    [spec       : querySpec,
                     fromDate   : fromDate,
                     toDate     : thruDate,
                     pageSize   : (pageSize != null ? pageSize as Integer : null),
                     // The run's own day, resolved in the window's zone rather than the JVM's. The
                     // time-sensitive branches compare a promised ship date against it, and reading a
                     // clock deeper in the stack would make the query depend on where it executed.
                     asOfDate   : asOfDateValue,
                     keepFields : (keepRecordFields instanceof List ? keepRecordFields : null),
                     // DAR-BE-318 (plan 3b-2b): no filters. Keep (the tenant's source filters and the unkeyed payment lines)
                     // runs in Spark over this file; only a conclusion lookup still leaves unkeyed lines out, as it always did.
                     conclusionLookup: conclusionLookup == true,
                     pageEnricher: omsStatusEnricher,
                     // DAR-BE-443: a live read walks id ranges of its table (one window scan per page made a month of
                     // sales lines ~12 s a page); a read the run snapshot answers is not NetSuite's to page.
                     sliceTable : served == null ? querySpec.fromTable : null],
                    served != null ? served.fetch : livePage)
        }
    } finally {
        served?.close?.call()
    }

    recordCount = extraction.recordCount ?: 0
    dataAvailable = extraction.dataAvailable == true
    warnings = ((extraction.warnings ?: []) as List) + pageRetryWarnings
    requestMetadata = [
            endpoint         : suiteQlUrl,
            windowFrom       : fromDate,
            windowThru       : thruDate,
            // DAR-BE-157: the run's window was not applied (a whole-catalogue template), so a clean run is not a clean window.
            windowIgnored    : unwindowed,
            pageCount        : extraction.pageCount,
            answeredFrom     : served != null ? "run snapshot" : "NetSuite",
            // DAR-BE-056: what the per-request timeout has to cover, measured.
            requestsSent     : pageMillis.size(),
            slowestRequestMs : pageMillis ? pageMillis.max() : null,
            totalRequestMs   : pageMillis ? pageMillis.sum() : 0L,
            requestTimeoutSec: NsSuiteQlPageRetry.REQUEST_TIMEOUT.seconds,
            pageRetries      : pageRetryWarnings.size(),
    ]
    if (hotwaxChangedOrders != null) requestMetadata.hotwaxChangedOrders = hotwaxChangedOrders

    String outputFileName = (fileName ?: "netsuite-orders-${fromDate}-${thruDate}.json").toString()
            .replaceAll("[^A-Za-z0-9._-]", "_")
    fileName = outputFileName
    fileLocation = DataManagerSupport.childLocation(outputBaseLocation, outputFileName)
    DataManagerSupport.moveIntoLocation(ec, workFile, fileLocation as String)
} catch (Exception e) {
    errors = [e.message ?: e.toString()]
    // The pages retried before the one that gave up, so a failed read still shows how it failed.
    warnings = (((warnings ?: []) as List) + pageRetryWarnings).unique()
    dataAvailable = false
    recordCount = 0
    fileLocation = null
    fileName = null
    changeMark = null
} finally {
    // The HTTP client is NsSuiteQlClient's one JVM-wide client (S41b F1), so nothing is closed here.
    if (workFile?.exists()) { try { workFile.delete() } catch (Exception ignored) { } }
}
