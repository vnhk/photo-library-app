package com.bervan.photolibrary.service;

import org.springframework.http.HttpStatus;

import java.io.IOException;

public class PhotoUploadException extends IOException {
    private final HttpStatus status;

    PhotoUploadException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
