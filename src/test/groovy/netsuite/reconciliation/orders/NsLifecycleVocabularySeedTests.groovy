package netsuite.reconciliation.orders

import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import netsuite.DataFileTypeGuardTests
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-BE-311 (audit 2026-11-18 row 2.14). darpan builds a NetSuite lifecycle from the NETSUITE_SUITEQL row's
 * lifecycleVocabularyJson, which this component's own seed sets. Read from the seed file: no Moqui, nothing from darpan.
 */
class NsLifecycleVocabularySeedTests {

    /**
     * What every lifecycle record showed before DAR-BE-311 (darpan LifecycleSupport.COLUMNS), in order. A lifecycle
     * saved now writes the same query rows, so it reads with the same SuiteQL.
     */
    static final List<List<String>> COLUMNS_BEFORE_DAR_BE_311 = [["internalId", "id"], ["order", "tranid"],
            ["date", "TO_CHAR(trandate, 'YYYY-MM-DD') AS trandate"],
            ["status", "BUILTIN.DF(status) AS status"], ["customer", "BUILTIN.DF(entity) AS customer"],
            ["total", "foreigntotal"], ["shippingMethod", "BUILTIN.DF(shipmethod) AS shipmethod"],
            ["reference", "otherrefnum"],
            ["itemsBackordered", "LINE_ITEMS(quantitybackordered) AS backordered"],
            ["customerDeposit", "DEPOSIT_WHEN(SalesOrd, F, 0) AS deposit"]]

    static Map seeded() {
        File seed = new File(DataFileTypeGuardTests.dataDir(), "NetSuiteConnectorSeedData.xml")
        def row = new XmlSlurper().parse(seed).children().find {
            it.name() == "darpan.reconciliation.SourceSystemConnector" && it.@systemEnumId.toString() == "NETSUITE_SUITEQL"
        }
        String json = row?.@lifecycleVocabularyJson?.toString()
        assertTrue(json as boolean, "the NETSUITE_SUITEQL row in ${seed.name} sets no lifecycleVocabularyJson")
        return (Map) new JsonSlurper().parseText(json)
    }

    @Test
    void everyLifecycleRecordShowsTheColumnsItShowedBefore() {
        assertEquals(COLUMNS_BEFORE_DAR_BE_311, seeded().columns)
    }
}
