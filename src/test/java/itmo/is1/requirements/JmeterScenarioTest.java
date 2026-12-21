package itmo.is1.requirements;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Контракты пользовательских путей. HTTP-поведение проверяется отдельным прогоном JMeter. */
class JmeterScenarioTest {
    private static Element root;
    private static List<Element> groups;

    private static Element next(Element element) {
        Node node = element.getNextSibling();
        while (node != null && !(node instanceof Element)) node = node.getNextSibling();
        assertNotNull(node, "после test element должен идти hashTree");
        return (Element) node;
    }

    private static List<Element> elements(Element element, String tag) {
        var nodes = element.getElementsByTagName(tag);
        List<Element> result = new ArrayList<>();
        for (int i = 0; i < nodes.getLength(); i++) result.add((Element) nodes.item(i));
        return result;
    }

    private static String prop(Element element, String name) {
        for (Element node : elements(element, "*")) {
            if (name.equals(node.getAttribute("name"))) return node.getTextContent();
        }
        return "";
    }

    private static Element group(String id) {
        return groups.stream().filter(g -> g.getAttribute("testname").startsWith(id + "."))
                .findFirst().orElseThrow(() -> new AssertionError("нет сценария " + id));
    }

    private static List<Element> requests(Element group) {
        return elements(next(group), "HTTPSamplerProxy");
    }

    private static Element request(String groupId, String title) {
        return requests(group(groupId)).stream()
                .filter(q -> q.getAttribute("testname").contains(title)).findFirst().orElseThrow();
    }

    private static String scripts(Element tree) {
        return elements(tree, "stringProp").stream()
                .filter(p -> "script".equals(p.getAttribute("name")))
                .map(Element::getTextContent).collect(Collectors.joining("\n"));
    }

    @BeforeAll
    static void parse() throws Exception {
        root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new File("jmeter/is1-concurrency.jmx")).getDocumentElement();
        groups = elements(root, "ThreadGroup");
    }

    @Test
    void allRequiredUserJourneysHaveTenUsersAndOneIteration() {
        Set<String> ids = groups.stream().map(g -> g.getAttribute("testname").split("\\.")[0])
                .collect(Collectors.toSet());
        assertTrue(ids.containsAll(Set.of("1", "2", "3", "3а", "4", "5", "6", "7",
                "9", "10", "11", "12", "13", "14", "15")));
        for (Element g : groups) {
            assertEquals("10", prop(g, "ThreadGroup.num_threads"));
            assertEquals("1", prop(g, "LoopController.loops"));
            assertFalse(requests(g).isEmpty());
        }
    }

    @Test
    void ordinaryJourneysAuthenticateAndAllHttpStepsHaveAssertions() {
        for (Element g : groups) {
            Element first = requests(g).get(0);
            String id = g.getAttribute("testname").split("\\.")[0];
            assertEquals(id.equals("9") ? "/is1/api/auth/register" : "/is1/api/auth/login",
                    prop(first, "HTTPSampler.path"));
            for (Element q : requests(g)) {
                assertFalse(elements(next(q), "JSR223Assertion").isEmpty(), q.getAttribute("testname"));
            }
        }
    }

    @Test
    void everyJsonBodyDeclaresItsContentType() {
        for (Element request : elements(root, "HTTPSamplerProxy")) {
            if (!"true".equals(prop(request, "HTTPSampler.postBodyRaw"))) continue;
            boolean jsonHeader = elements(next(request), "elementProp").stream()
                    .filter(p -> "Header".equals(p.getAttribute("elementType")))
                    .anyMatch(p -> "Content-Type".equals(prop(p, "Header.name"))
                            && "application/json".equals(prop(p, "Header.value")));
            assertTrue(jsonHeader, request.getAttribute("testname"));
        }
    }

    @Test
    void originalRacesWaitUntilUsersHaveReadTheForm() {
        for (String id : List.of("2", "3", "3а", "4", "5", "6", "7")) {
            List<Element> req = requests(group(id));
            int race = id.equals("4") ? 3 : List.of("2", "3", "3а").contains(id) ? 4 : 5;
            assertEquals(1, elements(next(req.get(race)), "SyncTimer").size());
            assertTrue(elements(next(req.get(0)), "SyncTimer").isEmpty());
        }
    }

    @Test
    void concurrentImportChecksTheArchiveOfEveryOperation() {
        assertTrue(scripts(next(request("4", "4.05 История"))).contains("op.fileAvailable"));
        assertTrue(scripts(next(request("4", "4.08 История"))).contains("op.fileAvailable"));
        for (String step : List.of("4.05а", "4.08а")) {
            Element download = request("4", step);
            assertEquals("/is1/api/imports/${archiveId}/file", prop(download, "HTTPSampler.path"));
            assertTrue(scripts(next(download)).contains("Arrays.equals"));
            assertTrue(scripts(next(download)).contains("'404'"));
        }
        Element independent = request("4", "4.07");
        assertEquals(1, elements(next(independent), "SyncTimer").size());
        assertTrue(scripts(next(independent)).contains("retryok"));
        assertTrue(scripts(next(request("1", "1.13"))).contains("Arrays.equals"));
    }

    @Test
    void duplicateLocationIsCorrectedBySelectingTheLocationReturnedByTheApi() {
        Element list = request("3а", "3а.08");
        assertTrue(scripts(next(list)).contains("selectedLocationId"));
        Element retry = request("3а", "3а.09");
        assertTrue(prop(retry, "Argument.value").contains("\"locationId\":${selectedLocationId}"));
        assertFalse(prop(retry, "Argument.value").contains("\"location\":"));
        assertTrue(scripts(next(retry)).contains("j.location.id"));
    }

    @Test
    void positionConflictIsCorrectedInTheSameLocation() {
        Element retry = request("3", "3.09");
        assertTrue(prop(retry, "Argument.value").contains("\"locationId\":${__P(updLoc)}"));
        assertTrue(scripts(next(retry)).contains("j.location.id"));
    }

    @Test
    void staleVersionRecoveryLoadsFreshDataAndSendsItsVersion() {
        Element g = group("5");
        assertTrue(scripts(next(request("5", "5.06"))).contains("j.field == 'version'"));
        assertFalse(elements(next(g), "IfController").isEmpty());
        assertFalse(elements(next(g), "CriticalSectionController").isEmpty());
        Element reload = request("5", "5.07");
        assertTrue(scripts(next(reload)).contains("fresh"));
        Element retry = request("5", "5.09");
        assertTrue(scripts(next(retry)).contains("version:p.version"));
        assertTrue(scripts(next(retry)).contains("j.version == (vars.get('retryVersion') as int)+1"));
        assertTrue(scripts(next(request("5", "5.10"))).contains("j.height"));
    }

    @Test
    void registrationRaceHasAUserCorrectionAndLoginWithTheChosenPassword() {
        Element first = request("9", "9.01");
        assertEquals(1, elements(next(first), "SyncTimer").size());
        assertTrue(scripts(next(first)).contains("j.field == 'username'"));
        assertFalse(elements(next(group("9")), "IfController").isEmpty());
        Element corrected = request("9", "9.02");
        assertTrue(scripts(next(corrected)).contains("registrationLogin"));
        assertTrue(scripts(next(corrected)).contains("vars.put('token',j.token)"),
                "после исправления логина список открывается с токеном новой регистрации");
        Element login = request("9", "9.03");
        assertEquals("/is1/api/auth/login", prop(login, "HTTPSampler.path"));
        assertTrue(scripts(next(login)).contains("registrationPassword"));
    }

    @Test
    void rollbackSelectsARealJournalEntryAndChecksBothDirectionsAndJournal() {
        String history = scripts(next(request("10", "10.08")));
        assertTrue(history.contains("rollbackChangeId"));
        assertTrue(history.contains("it.action == 'UPDATED'"));
        List<Element> rollbacks = requests(group("10")).stream()
                .filter(q -> prop(q, "HTTPSampler.path").endsWith("/rollback")).toList();
        assertEquals(2, rollbacks.size());
        assertTrue(prop(rollbacks.get(0), "Argument.value").contains("\"to\":\"BEFORE\""));
        assertTrue(prop(rollbacks.get(1), "Argument.value").contains("\"to\":\"AFTER\""));
        assertTrue(scripts(next(group("10"))).contains("it.action == 'ROLLED_BACK'"));
    }

    @Test
    void reassignmentChecksDependentsAndConflictPreservesTheOriginalObjects() {
        String successful = scripts(next(group("11")));
        assertTrue(successful.contains("reassignCoordinatesTo"));
        assertTrue(successful.contains("reassignLocationTo"));
        assertTrue(successful.contains("j.coordinates.id"));
        assertTrue(successful.contains("j.location.id"));
        String conflict = scripts(next(group("12")));
        assertTrue(conflict.contains("j.field == 'coordX'"));
        assertTrue(conflict.contains("j.version == p.version"));
        assertTrue(conflict.contains("j.total == 1"));
        assertEquals(2, requests(group("12")).stream()
                .filter(q -> prop(q, "HTTPSampler.method").equals("DELETE")).count());
    }

    @Test
    void positivePositionsSearchPagingAndAllFiveStatisticsAreCovered() {
        String positions = scripts(next(group("13")));
        assertTrue(positions.contains("groups.size()==2"));
        assertTrue(positions.contains("[1,3]"));
        String paths = requests(group("14")).stream().map(q -> prop(q, "HTTPSampler.path"))
                .collect(Collectors.joining("\n"));
        for (String value : List.of("page=0", "page=1", "order=asc", "order=desc",
                "hairColor=BLACK", "eyeColor=BLACK", "nationality=RUSSIA")) assertTrue(paths.contains(value));
        List<String> stats = requests(group("15")).stream().map(q -> prop(q, "HTTPSampler.path"))
                .filter(p -> p.contains("/stats/")).toList();
        assertEquals(5, stats.size());
        for (String value : List.of("height-sum", "min-height", "shorter-than", "hair-count", "eye-share")) {
            assertTrue(stats.stream().anyMatch(p -> p.contains(value)));
        }
        assertFalse(elements(next(group("15")), "WhileController").isEmpty());
        assertTrue(scripts(next(group("15"))).contains("statsPeople"));
    }

    @Test
    void crudAndFinalChecksVerifyValuesAndRecoveryRatherThanOnlyCodes() {
        String crud = scripts(next(request("1", "1.08")));
        assertTrue(crud.contains("j.height == '175.5'"));
        assertTrue(crud.contains("j.version == 2"));
        Element end = elements(root, "PostThreadGroup").get(0);
        String checks = scripts(next(end));
        assertTrue(checks.contains("recoveredCount"));
        assertTrue(checks.contains("registrationWinnerPassword"));
        assertTrue(checks.contains("registrationDuplicates"));
    }
}
