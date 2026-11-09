package com.sawt.common.exception;

public record ValidationErrorDetail(
        String field,
        String code,
        String message
) {}
