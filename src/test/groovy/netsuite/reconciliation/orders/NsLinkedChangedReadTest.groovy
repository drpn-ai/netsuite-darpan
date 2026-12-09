package netsuite.reconciliation.orders

import groovy.json.JsonSlurper
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

import java.time.LocalDate

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse
import static org.junit.jupiter.api.Assertions.assertThrows
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-431. An audit's read by change of a query with linked-record columns (LINKED, LINKED_RECORDS, LINKED_LOCATIONS,
 * LINE_LINKED, DEPOSIT_WHEN): first the orders whose linked documents changed (their header or a line stamp), read from the
 * link table, then the change read with those orders added. Measured on gorjana 2026-12-09 (read-only): a deposit applied
 * moves only its line stamp; an invoice applied moves its header stamp; a fulfillment deleted moves its sales order's line
 * stamp about 2 s later (two clean cases), and a weekly whole read backs that up (Aditi's choice (a)).
 *
 * <p>Pure: no Moqui, no NetSuite account.</p>
 */
class NsLinkedChangedReadTest {

    static final String FROM = "2026-11-01"
    static final String THRU = "2026-12-09"
    static final String CHANGED = "2026-12-08"
    static final LocalDate WEDNESDAY = LocalDate.parse("2026-12-09")
    static final LocalDate THURSDAY = LocalDate.parse("2026-12-10")

    @AfterEach
    void reset() {
        NsSuiteQlOrderSupport.resetForTests()
    }

    private static Map<String, Object> spec(String linkedColumn) {
        NsSuiteQlOrderSupport.todayForWeeklyRead = { -> WEDNESDAY }
        return NsSuiteQlOrderSupport.normalizeSpec([nsSuiteQlSourceQueryId: "Q431", recordType: "SalesOrd", fromTable: "transaction",
                                                    dateColumn: "trandate"],
                [[recordFieldName: "tranId", sourceColumn: "tranid", sequenceNum: 1],
                 [recordFieldName: "linked", sourceColumn: linkedColumn, sequenceNum: 2]])
    }

    private static Map<String, Object> salesLines(String linkedColumn) {
        NsSuiteQlOrderSupport.todayForWeeklyRead = { -> WEDNESDAY }
        return NsSuiteQlOrderSupport.normalizeSpec([nsSuiteQlSourceQueryId: "Q431L", recordType: "SalesOrd", fromTable: "transaction",
                                                    dateColumn: "trandate", queryTemplate: "SALES_LINES", lineKeyColumn: "custcol_hc_order_line_id",
                                                    joinKeyFieldName: "orderId", originFieldName: "orderOrigin"],
                [[recordFieldName: "orderId", sourceColumn: "custbody_hc_order_id", sequenceNum: 1],
                 [recordFieldName: "linked", sourceColumn: linkedColumn, sequenceNum: 2]])
    }

    /** A NetSuite stand-in: a link-table query answers linkedIds, any other one rows per query (records). */
    static class Fake {
        final List<String> sent = []
        List<Long> linkedIds = []
        Closure<List<Map>> rowsFor = { String query -> [] }

        Closure fetcher() {
            return { String query, int limit, int offset ->
                String base = SuiteQlKeysetFake.baseQuery(query)
                sent << base
                if (base.contains(" FROM nexttransactionlink l ") || base.contains(" FROM nexttransactionlinelink l ")) {
                    return [items: linkedIds.collect { [id: it] }, hasMore: false]
                }
                return [items: rowsFor.call(base), hasMore: false]
            }
        }

        List<String> linkReads() { sent.findAll { it.contains(" l JOIN transaction c ON c.id = l.nextdoc ") } }
        List<String> recordReads() { sent.findAll { !it.contains(" l JOIN transaction c ON c.id = l.nextdoc ") } }
    }

    private static Map stream(Map<String, Object> s, Fake fake) {
        StringWriter out = new StringWriter()
        NsSuiteQlOrderSupport.streamOrdersToWriter(out, [spec: s, fromDate: FROM, toDate: THRU, asOfDate: THRU], fake.fetcher())
        return (Map) new JsonSlurper().parseText(out.toString())
    }

    private static String stamps(String alias) {
        String from = "TO_DATE('${CHANGED}', 'YYYY-MM-DD')"
        return "(${alias}.lastmodifieddate >= ${from} OR ${alias}.id IN (SELECT cl.transaction FROM transactionline cl " +
                "WHERE cl.linelastmodifieddate >= ${from}))"
    }

    @Test
    void aChangedLinkedDocPullsItsParentIn() {
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip, CustInvc) AS linked"), CHANGED)
        Fake fake = new Fake(linkedIds: [501L, 502L])
        stream(s, fake)
        assertEquals(["SELECT DISTINCT l.previousdoc AS id FROM nexttransactionlink l JOIN transaction c ON c.id = l.nextdoc " +
                              "JOIN transaction p ON p.id = l.previousdoc WHERE c.type IN ('ItemShip', 'CustInvc') AND ${stamps('c')} " +
                              "AND p.type = 'SalesOrd' AND p.trandate >= TO_DATE('${FROM}', 'YYYY-MM-DD') " +
                              "AND p.trandate < TO_DATE('${THRU}', 'YYYY-MM-DD') ORDER BY l.previousdoc"], fake.linkReads())
        assertEquals(1, fake.recordReads().size(), "two orders fit the change read itself")
        assertTrue(fake.recordReads()[0].contains(" OR id IN (501, 502)) "), fake.recordReads()[0])
    }

    @Test
    void aCustomerDepositAppliedIsCaughtByItsLineStamp() {
        // gorjana 2026-12-09: 877 deposits applied since Dec 1 kept an older lastmodifieddate; each one's line stamp moved
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED_RECORDS(CustDep) AS linked"), CHANGED)
        Fake fake = new Fake()
        stream(s, fake)
        String link = fake.linkReads().first()
        assertTrue(link.contains("WHERE c.type IN ('CustDep') AND ${stamps('c')} ".toString()), link)
        Map<String, Object> deposit = NsSuiteQlOrderSupport.applyChangedSince(spec("DEPOSIT_WHEN(SalesOrd, F, 0) AS linked"), CHANGED)
        Fake whenFake = new Fake()
        stream(deposit, whenFake)
        assertTrue(whenFake.linkReads().first().contains("WHERE c.type IN ('CustDep') AND ${stamps('c')} ".toString()), whenFake.linkReads().first())
    }

    @Test
    void aDeletedFulfillmentIsCaughtByTheOrdersOwnLineStamp() {
        // gorjana 2026-12-09: a deleted fulfillment leaves no link and no record, but its sales order's line stamp moves
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(salesLines("LINE_LINKED(ItemShip) AS linked"), CHANGED)
        Fake fake = new Fake()
        stream(s, fake)
        assertTrue(fake.linkReads().first().startsWith("SELECT DISTINCT l.previousdoc AS id FROM nexttransactionlinelink l "), fake.linkReads().first())
        assertTrue(fake.recordReads().first().contains("OR t.id IN (SELECT cl.transaction FROM transactionline cl WHERE cl.linelastmodifieddate >= " +
                "TO_DATE('${CHANGED}', 'YYYY-MM-DD'))"), fake.recordReads().first())
    }

    @Test
    void moreThanAThousandOrdersAreReadInBatchesOfAThousandBesideTheChangeRead() {
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip) AS linked"), CHANGED)
        Fake fake = new Fake(linkedIds: (1L..2500L).toList())
        fake.rowsFor = { String q -> q.contains("NOT IN") ? [[tranid: "B${fake.sent.size()}"]] : [[tranid: "C1"]] }
        Map doc = stream(s, fake)
        List<String> reads = fake.recordReads()
        assertEquals(4, reads.size(), "the change read, then 1000 + 1000 + 500")
        assertFalse(reads[0].contains("NOT IN"), "the change read names no linked order: ${reads[0]}")
        assertFalse(reads[0].contains(" OR id IN (1, "), reads[0])
        List<List<String>> batches = reads.drop(1).collect { String q -> (q =~ /AND id IN \(([0-9, ]+)\) AND id NOT IN/)[0][1].split(", ") as List<String> }
        assertEquals([1000, 1000, 500], batches*.size())
        assertEquals((1..2500).collect { it.toString() }, batches.flatten())
        // the change read's own terms, on x: an order it already holds is not read again
        assertTrue(reads[1].contains("AND id NOT IN (SELECT x.id FROM transaction x WHERE x.id IN (1, 2, "), reads[1])
        assertTrue(reads[1].contains(") AND (x.lastmodifieddate >= TO_DATE('${CHANGED}', 'YYYY-MM-DD') OR x.id IN (SELECT cl.transaction " +
                "FROM transactionline cl WHERE cl.linelastmodifieddate >= TO_DATE('${CHANGED}', 'YYYY-MM-DD')) OR x.trandate >= " +
                "TO_DATE('${CHANGED}', 'YYYY-MM-DD')) ) ORDER BY id"), reads[1])
        assertTrue(reads.drop(1).every { it.contains("AND trandate >= TO_DATE('${FROM}', 'YYYY-MM-DD') AND trandate < TO_DATE('${THRU}', 'YYYY-MM-DD') ") },
                "each batch stays in the window")
        assertEquals(["C1", "B3", "B4", "B5"], ((List<Map>) doc.records)*.tranId, "every read's records, each once")
        assertEquals(2500, doc.metadata.linkedChangedOrderCount)
        assertEquals(3, doc.metadata.linkedBatchCount)
    }

    @Test
    void moreThanTwentyBatchesRefuseSoTheWholeWindowIsRead() {
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip) AS linked"), CHANGED)
        Fake fake = new Fake(linkedIds: (1L..20001L).toList())
        IllegalArgumentException e = assertThrows(IllegalArgumentException) { stream(s, fake) }
        assertTrue(e.message.startsWith(NsSuiteQlOrderSupport.CHANGED_READ_REFUSED + ": ") && e.message.contains("20001"), e.message)
        assertEquals([], fake.recordReads(), "refused before any record is read")
        // exactly 20 batches still read
        Fake atCap = new Fake(linkedIds: (1L..20000L).toList())
        stream(NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip) AS linked"), CHANGED), atCap)
        assertEquals(21, atCap.recordReads().size())
    }

    @Test
    void onThursdaysALinkedQueryIsReadWhole() {
        Map<String, Object> linked = spec("LINKED(ItemShip) AS linked")
        NsSuiteQlOrderSupport.todayForWeeklyRead = { -> THURSDAY }
        IllegalArgumentException e = assertThrows(IllegalArgumentException) { NsSuiteQlOrderSupport.applyChangedSince(linked, CHANGED) }
        assertTrue(e.message.startsWith(NsSuiteQlOrderSupport.CHANGED_READ_REFUSED + ": ") && e.message.contains("Thursday"), e.message)
        // the refusal is darpan's signal to read the whole window: a real read of every record, never a skip
        Fake fake = new Fake()
        fake.rowsFor = { String q -> [[tranid: "SO1"], [tranid: "SO2"]] }
        Map doc = stream(spec("LINKED(ItemShip) AS linked"), fake)
        assertEquals([], fake.linkReads(), "a whole read needs no linked pre-read")
        assertEquals("SELECT tranid, ", fake.recordReads()[0].substring(0, 15))
        assertFalse(fake.recordReads()[0].contains("lastmodifieddate"), "the whole window, nothing narrowed: ${fake.recordReads()[0]}")
        assertEquals(2, ((List) doc.records).size())
        // a query with no linked column keeps its read by change on Thursdays
        NsSuiteQlOrderSupport.todayForWeeklyRead = { -> THURSDAY }
        Map<String, Object> plain = NsSuiteQlOrderSupport.normalizeSpec([nsSuiteQlSourceQueryId: "Q0", recordType: "SalesOrd",
                fromTable: "transaction", dateColumn: "trandate"], [[recordFieldName: "tranId", sourceColumn: "tranid", sequenceNum: 1]])
        assertEquals(CHANGED, NsSuiteQlOrderSupport.applyChangedSince(plain, CHANGED).changedFrom)
    }

    @Test
    void nothingChangedReadsNothingExtra() {
        Map<String, Object> s = NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip) AS linked"), CHANGED)
        Fake fake = new Fake()
        Map doc = stream(s, fake)
        assertEquals(1, fake.linkReads().size())
        assertEquals(1, fake.recordReads().size(), "no batch")
        String plainChanged = "AND (lastmodifieddate >= TO_DATE('${CHANGED}', 'YYYY-MM-DD') OR id IN (SELECT cl.transaction FROM " +
                "transactionline cl WHERE cl.linelastmodifieddate >= TO_DATE('${CHANGED}', 'YYYY-MM-DD')) OR trandate >= TO_DATE('${CHANGED}', 'YYYY-MM-DD')) "
        assertTrue(fake.recordReads()[0].contains(plainChanged + "ORDER BY id"), fake.recordReads()[0])
        assertEquals(0, doc.metadata.linkedChangedOrderCount)
    }

    @Test
    void aKeptCopyStillRefusesALinkedColumn() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException) {
            NsSuiteQlOrderSupport.applyReadMode(spec("LINKED(ItemShip) AS linked"), "darpanStamp", true)
        }
        assertTrue(e.message.contains("cannot be kept"), e.message)
    }

    @Test
    void theLinkedReadAvoidsTheSuiteQlQuirks() {
        // gorjana 2026-12-09: SUM(CASE ...) and an alias named total answer no rows
        Fake fake = new Fake(linkedIds: (1L..1500L).toList())
        stream(NsSuiteQlOrderSupport.applyChangedSince(spec("LINKED(ItemShip) AS linked"), CHANGED), fake)
        fake.sent.each { String q ->
            assertFalse(q.toUpperCase().contains("SUM(CASE"), q)
            assertFalse((q =~ /(?i)\bAS total\b/).find(), q)
        }
    }
}
