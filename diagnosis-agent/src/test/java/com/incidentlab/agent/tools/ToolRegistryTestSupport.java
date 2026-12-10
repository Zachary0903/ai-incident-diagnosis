package com.incidentlab.agent.tools;

import java.util.List;

/** Exposes the tool fixtures to tests in other packages. */
public final class ToolRegistryTestSupport {

    private ToolRegistryTestSupport() {
    }

    public static List<AgentTool> allTools() {
        return ToolRegistryTest.allTools();
    }

    public static int toolCount() {
        return ToolRegistry.ORDER.size();
    }
}
