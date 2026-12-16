package com.incidentlab.agent.eval;

import com.incidentlab.agent.observability.TimeWindow;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.yaml.snakeyaml.Yaml;

/** The parts of a {@code scenarios/Fxx-*.yaml} file the evaluation needs. Only the symptom may reach the agent. */
public record Scenario(String id, String symptom, String expectedService, List<Pattern> mentions) {

    /** A recorded incident: the telemetry window in which a scenario's symptom is diagnosed. */
    public record Case(String id, Scenario scenario, TimeWindow window) {
    }

    /** All gradable scenarios in a directory, by id. */
    public static Map<String, Scenario> load(Path directory) throws IOException {
        Map<String, Scenario> scenarios = new TreeMap<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yaml")).sorted().toList()) {
                Map<String, Object> yaml = read(file);
                if (!(yaml.get("expected") instanceof Map<?, ?> expected)) {
                    continue;
                }
                List<Pattern> mentions = new ArrayList<>();
                for (Object regex : (List<?>) expected.get("mentions")) {
                    mentions.add(Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.DOTALL));
                }
                String id = yaml.get("id").toString();
                scenarios.put(id, new Scenario(id, yaml.get("symptom").toString(), expected.get("service").toString(), mentions));
            }
        }
        return scenarios;
    }

    public static List<Case> loadCases(Path file, Map<String, Scenario> scenarios) throws IOException {
        List<Case> cases = new ArrayList<>();
        for (Object item : (List<?>) read(file).get("cases")) {
            Map<?, ?> c = (Map<?, ?>) item;
            Scenario scenario = scenarios.get(c.get("scenario").toString());
            if (scenario == null) {
                throw new IllegalArgumentException(file + ": no gradable scenario " + c.get("scenario"));
            }
            cases.add(new Case(c.get("id").toString(), scenario, new TimeWindow(
                    TimeWindow.parseInstant(c.get("start").toString()), TimeWindow.parseInstant(c.get("end").toString()))));
        }
        return cases;
    }

    private static Map<String, Object> read(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file)) {
            return new Yaml().load(reader);
        }
    }
}
