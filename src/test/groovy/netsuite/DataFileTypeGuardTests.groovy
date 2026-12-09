package netsuite

import groovy.xml.XmlSlurper
import org.junit.jupiter.api.Test

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertFalse

/**
 * DAR-BE-154. A deploy loads data by type, and only `darpan-seed` (darpan-docker-config docker/entrypoint.sh and
 * docker/prod/entrypoint.sh: -Ptypes=darpan-seed; darpan's loadDarpanUpgradeData). A data file of any other type reaches
 * a fresh database but never UAT or prod (darpan-hotwax's packed-shipments file shipped as "seed" and would never have
 * loaded). Every file in data/ is darpan-seed unless it is listed here with the reason it must not load at deploy.
 */
class DataFileTypeGuardTests {

    static final String DEPLOY_TYPE = "darpan-seed"

    /** File name -> why a deploy must not load it. Empty: everything here is reference data a deploy must apply. */
    static final Map<String, String> NOT_LOADED_AT_DEPLOY = [:]

    static File dataDir() {
        return [new File("data"), new File("runtime/component/netsuite-darpan/data")].find { it.isDirectory() }
    }

    @Test
    void everyDataFileLoadsAtDeploy() {
        File dir = dataDir()
        List<File> files = (dir?.listFiles()?.findAll { it.name.endsWith(".xml") } ?: []) as List<File>
        assertFalse(files.isEmpty(), "data/ holds no XML: the guard would pass on nothing")
        Map<String, String> wrong = new TreeMap<String, String>()
        files.each { File f ->
            String type = new XmlSlurper().parse(f).@type.toString()
            if (type != DEPLOY_TYPE && !NOT_LOADED_AT_DEPLOY.containsKey(f.name)) wrong.put(f.name, type)
        }
        assertEquals([:], wrong, "a data file a deploy never loads (type is not ${DEPLOY_TYPE}): file -> its type")
        NOT_LOADED_AT_DEPLOY.keySet().each { String name ->
            File f = new File(dir, name)
            assertFalse(f.exists() && new XmlSlurper().parse(f).@type.toString() == DEPLOY_TYPE,
                    "${name} is ${DEPLOY_TYPE} now: drop it from NOT_LOADED_AT_DEPLOY")
        }
    }
}
