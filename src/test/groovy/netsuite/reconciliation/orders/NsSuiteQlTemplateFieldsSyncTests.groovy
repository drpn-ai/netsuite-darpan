package netsuite.reconciliation.orders

import groovy.json.JsonSlurper
import groovy.xml.XmlSlurper
import netsuite.DataFileTypeGuardTests
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertTrue

/**
 * DAR-UI-064, DAR-BE-311. darpan offers a SuiteQL query's template fields to the run builder from the NETSUITE_SUITEQL
 * connector row (queryTemplateFieldsJson), which this component's own seed sets (data/NetSuiteConnectorSeedData.xml). A
 * field the template adds but the builder does not offer cannot be keyed or compared; one offered but never added matches
 * nothing. Read from the seed file itself: no Moqui, and nothing imported from darpan.
 */
class NsSuiteQlTemplateFieldsSyncTests {

    /** What darpan offered from its own copy (AutomationSourceOptionsSupport.SUITEQL_TEMPLATE_FIELDS) before DAR-BE-311. */
    static final Map<String, List<String>> OFFERED_BEFORE_DAR_BE_311 = [
            SALES_LINES        : ["orderLineId", "lineId", "lineState", "lineLocation", "itemType", "quantityShipped",
                                  "quantityBilled", "quantityBackordered", "lineClosed", "itemName", "lineAmount", "nsUnkeyedLine"],
            STATE_CONTRADICTION: ["contradiction", "contradictionBrief"],
    ]

    static Map<String, List<String>> seeded() {
        File seed = new File(DataFileTypeGuardTests.dataDir(), "NetSuiteConnectorSeedData.xml")
        def row = new XmlSlurper().parse(seed).children().find {
            it.name() == "darpan.reconciliation.SourceSystemConnector" && it.@systemEnumId.toString() == "NETSUITE_SUITEQL"
        }
        String json = row?.@queryTemplateFieldsJson?.toString()
        assertTrue(json as boolean, "the NETSUITE_SUITEQL row in ${seed.name} sets no queryTemplateFieldsJson")
        return (Map<String, List<String>>) new JsonSlurper().parseText(json)
    }

    @Test
    void theSeedOffersWhatDarpanOfferedBeforeInTheSameOrder() {
        assertEquals(OFFERED_BEFORE_DAR_BE_311, seeded())
        assertEquals(OFFERED_BEFORE_DAR_BE_311.keySet() as List, seeded().keySet() as List)
    }

    @Test
    void theRunBuilderOffersExactlyTheFieldsTheTemplatesAdd() {
        // DAR-BE-318 (plan 3b-2b): plus the field SALES_LINES derives itself (nsUnkeyedLine), shown like any other (Aditi).
        Set<String> added = ((NsSuiteQlOrderSupport.TEMPLATE_RECORD_COLUMNS as Map<String, String>).values() +
                NsSuiteQlOrderSupport.DERIVED_SALES_LINES_FIELDS) as Set<String>
        assertEquals(added, seeded().values().flatten() as Set<String>)
    }
}
