package com.example.vtlab.web;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.ResourceAccessException;

@RestControllerAdvice
public class ApiErrors {

    @ExceptionHandler(CannotGetJdbcConnectionException.class)
    ProblemDetail poolExhausted(CannotGetJdbcConnectionException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Timed out waiting for a Hikari connection. The pool size is the limit; virtual threads do not add connections.");
        problem.setTitle("Database connection pool exhausted");
        return problem;
    }

    @ExceptionHandler(DataAccessException.class)
    ProblemDetail database(DataAccessException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, "Database call failed.");
        problem.setTitle("Database error");
        return problem;
    }

    @ExceptionHandler(ResourceAccessException.class)
    ProblemDetail downstream(ResourceAccessException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.BAD_GATEWAY, "Downstream call failed: " + ex.getMessage());
        problem.setTitle("Downstream unavailable");
        return problem;
    }
}
