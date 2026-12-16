package com.incidentlab.agent.eval;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Grades a diagnosis against a scenario with fixed rules, so a verdict never changes between runs
 * and anyone can check it. A root cause is correct if it names the expected service and its
 * component and cause together match every expected pattern. The evidence and the summary are not
 * graded: naming the right component only there doesn't count as having diagnosed it.
 */
public final class Grader {

    private Grader() {
    }

    /**
     * @param causeRank   rank of the first correct root cause, 0 if none is correct
     * @param serviceRank rank of the first root cause in the expected service, 0 if none
     * @param why         what was wrong with the top root cause; empty if it is correct
     */
    public record Grade(int causeRank, int serviceRank, String why) {

        public boolean top1() {
            return causeRank == 1;
        }

        public boolean top3() {
            return causeRank >= 1 && causeRank <= 3;
        }

        public boolean top1Service() {
            return serviceRank == 1;
        }
    }

    public static Grade grade(JsonNode diagnosis, Scenario scenario) {
        if (diagnosis == null || diagnosis.path("root_causes").isEmpty()) {
            return new Grade(0, 0, "no diagnosis");
        }
        List<JsonNode> causes = new ArrayList<>();
        diagnosis.path("root_causes").forEach(causes::add);
        causes.sort((a, b) -> Integer.compare(a.path("rank").asInt(), b.path("rank").asInt()));
        int causeRank = 0;
        int serviceRank = 0;
        for (int i = causes.size(); i >= 1; i--) {
            JsonNode cause = causes.get(i - 1);
            if (service(cause).equals(scenario.expectedService())) {
                serviceRank = i;
            }
            if (problems(cause, scenario).isEmpty()) {
                causeRank = i;
            }
        }
        return new Grade(causeRank, serviceRank, String.join("; ", problems(causes.get(0), scenario)));
    }

    private static List<String> problems(JsonNode cause, Scenario scenario) {
        List<String> problems = new ArrayList<>();
        if (!service(cause).equals(scenario.expectedService())) {
            problems.add("service is " + service(cause) + ", not " + scenario.expectedService());
        }
        String text = cause.path("component").asString("") + "\n" + cause.path("cause").asString("");
        for (Pattern p : scenario.mentions()) {
            if (!p.matcher(text).find()) {
                problems.add("doesn't mention /" + p.pattern() + "/");
            }
        }
        return problems;
    }

    private static String service(JsonNode cause) {
        return cause.path("service").asString("").strip().toLowerCase();
    }
}
