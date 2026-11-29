package com.devrelay.engine.exception;

/** A template could not be resolved at run time, for example because a secret is not defined. */
public class TemplateException extends RuntimeException {

    public TemplateException(String message) {
        super(message);
    }
}
