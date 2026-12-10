package com.incidentlab.agent.observability;

/**
 * A backend rejected or failed a query. The message is written for the model: it is returned
 * as an error tool result so the agent can fix its query and retry.
 */
public class BackendQueryException extends RuntimeException {

    public BackendQueryException(String message) {
        super(message);
    }

    public BackendQueryException(String message, Throwable cause) {
        super(message, cause);
    }
}
