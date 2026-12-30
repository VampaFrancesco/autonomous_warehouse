package it.se4as.warehouse.communication;

import com.fasterxml.jackson.databind.DeserializationFeature;
import it.se4as.warehouse.model.Protocol.ApiErrorDto;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;

@RestControllerAdvice
public class ProtocolExceptionHandler {

    @Bean
    Jackson2ObjectMapperBuilderCustomizer protocolJacksonCustomizer() {
        return builder -> builder
                .featuresToEnable(
                        DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                        DeserializationFeature.FAIL_ON_TRAILING_TOKENS
                )
                .featuresToDisable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    @ExceptionHandler(ProtocolException.class)
    public ResponseEntity<ApiErrorDto> handleProtocolException(ProtocolException ex) {
        return ResponseEntity.status(ex.getStatus())
                .body(ApiErrorDto.of(ex.getCode(), ex.getMessage(), ex.getDetails()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorDto> handleUnreadableJson(HttpMessageNotReadableException ex) {
        String detail = ex.getMostSpecificCause() != null
                ? ex.getMostSpecificCause().getMessage()
                : ex.getMessage();
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiErrorDto.of(
                        "MALFORMED_JSON",
                        "Payload JSON malformato o incompleto",
                        detail != null ? List.of(detail) : List.of()
                ));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<ApiErrorDto> handleBadRequestParameters(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiErrorDto.of("INVALID_REQUEST_PARAMETER", "Parametro mancante o invalido", List.of(ex.getMessage())));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiErrorDto> handleIllegalArgument(IllegalArgumentException ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiErrorDto.of("INVALID_ARGUMENT", ex.getMessage()));
    }

    public static class ProtocolException extends RuntimeException {
        private final HttpStatus status;
        private final String code;
        private final List<String> details;

        public ProtocolException(HttpStatus status, String code, String message, List<String> details, Throwable cause) {
            super(message, cause);
            this.status = status;
            this.code = code;
            this.details = details == null ? List.of() : List.copyOf(details);
        }

        public static ProtocolException badRequest(String code, String message, List<String> details) {
            return new ProtocolException(HttpStatus.BAD_REQUEST, code, message, details, null);
        }

        public static ProtocolException conflict(String code, String message) {
            return new ProtocolException(HttpStatus.CONFLICT, code, message, List.of(), null);
        }

        public static ProtocolException notFound(String code, String message) {
            return new ProtocolException(HttpStatus.NOT_FOUND, code, message, List.of(), null);
        }

        public static ProtocolException badGateway(String code, String message, Throwable cause) {
            return new ProtocolException(HttpStatus.BAD_GATEWAY, code, message, List.of(), cause);
        }

        public HttpStatus getStatus() {
            return status;
        }

        public String getCode() {
            return code;
        }

        public List<String> getDetails() {
            return details;
        }
    }
}
