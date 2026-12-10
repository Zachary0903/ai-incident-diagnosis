package com.incidentlab.agent.tools;

import java.util.List;
import java.util.Map;

/**
 * A read-only investigation tool the model can call.
 *
 * <p>Results are compact plain text written for the model to read: summaries first, then a
 * bounded number of examples, with every number labelled with its unit and time.
 */
public interface AgentTool {

    String name();

    /** Tells the model what the tool returns and when to call it. */
    String description();

    /** JSON Schema {@code properties} of the input object, in a fixed order (see {@link Schemas}). */
    Map<String, Object> inputProperties();

    default List<String> requiredInputs() {
        return List.of();
    }

    /** @throws IllegalArgumentException for invalid input; the message is shown to the model */
    String execute(ToolInput input);
}
