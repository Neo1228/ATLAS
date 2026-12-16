package com.atlas.inventorylocation.exception;

import com.atlas.inventorylocation.dto.response.InventoryErrorResponse;
import java.sql.SQLException;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class InventoryLocationExceptionHandler {
    @ExceptionHandler(InventoryLocationException.class)
    public ResponseEntity<InventoryErrorResponse> handleInventoryException(InventoryLocationException exception) {
        return ResponseEntity.status(statusFor(exception.code()))
                .body(new InventoryErrorResponse(exception.code().name(), exception.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<InventoryErrorResponse> handleInvalidRequest(MethodArgumentNotValidException exception) {
        return ResponseEntity.badRequest()
                .body(new InventoryErrorResponse("INVALID_REQUEST", "Request validation failed"));
    }

    @ExceptionHandler(UncategorizedSQLException.class)
    public ResponseEntity<InventoryErrorResponse> handleUncategorized(UncategorizedSQLException exception) {
        SQLException sql = exception.getSQLException();
        String state = sql == null ? null : sql.getSQLState();
        if ("40P01".equals(state) || "55P03".equals(state) || "57014".equals(state)) {
            return retryableUnavailable();
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new InventoryErrorResponse("INTERNAL_ERROR", "Inventory operation failed"));
    }

    @ExceptionHandler({CannotCreateTransactionException.class, CannotGetJdbcConnectionException.class,
            QueryTimeoutException.class, DataAccessResourceFailureException.class,
            PessimisticLockingFailureException.class, CannotAcquireLockException.class})
    public ResponseEntity<InventoryErrorResponse> capacityUnavailable(Exception exception) {
        return retryableUnavailable();
    }

    private static ResponseEntity<InventoryErrorResponse> retryableUnavailable() {
        int retryAfter = ThreadLocalRandom.current().nextInt(1, 4);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter))
                .body(new InventoryErrorResponse("SERVICE_UNAVAILABLE", "Inventory service is temporarily unavailable"));
    }

    private HttpStatus statusFor(InventoryLocationException.Code code) {
        return switch (code) {
            case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case INSUFFICIENT_STOCK, IDEMPOTENCY_CONFLICT, INVALID_STATE, RESERVATION_EXPIRED,
                    RESERVATION_CANCELLED -> HttpStatus.CONFLICT;
        };
    }
}
