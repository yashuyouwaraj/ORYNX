package com.orynx.orchestrator.form;

public class FormValidationException extends RuntimeException {
    private final String field;

    public FormValidationException(String message) {
        super(message);
        this.field = null;
    }

    public FormValidationException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String getField() {
        return field;
    }
}
