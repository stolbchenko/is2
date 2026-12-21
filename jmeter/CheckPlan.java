import groovy.lang.GroovyClassLoader;
import org.apache.jmeter.save.SaveService;
import org.apache.jmeter.util.JMeterUtils;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.LinkedHashSet;
import java.util.Set;

/** Загрузка плана настоящим JMeter и компиляция JSR223-скриптов без выполнения HTTP-запросов. */
class CheckPlan {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Аргументы: JMETER_DIR plan.jmx");
        JMeterUtils.setJMeterHome(args[0]);
        JMeterUtils.loadJMeterProperties(args[0] + "/bin/jmeter.properties");
        SaveService.loadProperties();
        SaveService.loadTree(new File(args[1]));
        var document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new File(args[1]));
        var properties = document.getElementsByTagName("stringProp");
        Set<String> scripts = new LinkedHashSet<>();
        for (int i = 0; i < properties.getLength(); i++) {
            Element property = (Element) properties.item(i);
            if ("script".equals(property.getAttribute("name"))) scripts.add(property.getTextContent());
        }
        try (var groovy = new GroovyClassLoader()) {
            int index = 0;
            for (String source : scripts) groovy.parseClass(source, "PlanScript" + (++index) + ".groovy");
        }
        System.out.printf("Plan loaded; groups=%d, HTTP definitions=%d, unique scripts compiled=%d%n",
                document.getElementsByTagName("ThreadGroup").getLength(),
                document.getElementsByTagName("HTTPSamplerProxy").getLength(), scripts.size());
    }
}
