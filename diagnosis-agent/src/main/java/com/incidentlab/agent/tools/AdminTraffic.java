package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.TempoClient.Span;

/**
 * Evaluation hygiene: the lab's fault switches are HTTP calls to {@code /admin/faults/{id}/...},
 * so their traces name the injected fault (e.g. {@code /admin/faults/missing-index/enable}).
 * Tools never return them. A hidden trace is reported exactly like a missing one.
 */
final class AdminTraffic {

    private AdminTraffic() {
    }

    static boolean isAdmin(String routeOrName) {
        return routeOrName != null && routeOrName.contains("/admin/");
    }

    static boolean isAdmin(Span span) {
        return isAdmin(span.name())
                || isAdmin(span.attributes().get("http.route"))
                || isAdmin(span.attributes().get("url.path"))
                || isAdmin(span.attributes().get("url.full"));
    }
}
