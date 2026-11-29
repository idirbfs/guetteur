package com.homelab.app.web;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.ErrorResponse;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.converter.HttpMessageConversionException;
import org.springframework.validation.BindException;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

@RestControllerAdvice
public class RestExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(RestExceptionHandler.class);

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, String>> notFound(ResourceNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<Map<String, String>> conflict(ConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(e.getCode() == null ? Map.of("error", e.getMessage())
                : Map.of("error", e.getMessage(), "code", e.getCode()));
    }

    /** Droit manquant : 403 avec le code du droit dans le message (« Droit manquant : A:JOB:WRITE »). */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, String>> refuse(AccessDeniedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", String.valueOf(e.getMessage()), "code", "DROIT_MANQUANT"));
    }

    /** Conception refusée : message du premier problème + liste détaillée {ref, field, message}. */
    @ExceptionHandler(DesignValidationException.class)
    public ResponseEntity<Map<String, Object>> designInvalide(DesignValidationException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage(), "problems", e.getProblems(), "code", "INVALIDE"));
    }

    /** Requête invalide signalée par l'application : 400, le message s'adresse à l'utilisateur. */
    @ExceptionHandler(RequeteInvalide.class)
    public ResponseEntity<Map<String, String>> badRequest(RequeteInvalide e) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage()), "code", e.getCode()));
    }

    /**
     * Valeur saisie mal formée (nombre, date) que le code convertit lui-même (paramètres de filtres, curseurs…) : 400.
     * Spring traite déjà ses propres conversions (paramètres typés, corps JSON).
     */
    @ExceptionHandler({NumberFormatException.class, DateTimeParseException.class})
    public ResponseEntity<Map<String, String>> valeurMalFormee(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("error", "Valeur mal formée : " + e.getMessage(), "code", "INVALIDE"));
    }

    /**
     * Toute autre exception : erreur interne. Une {@link IllegalArgumentException} qui n'est pas une
     * {@link RequeteInvalide} vient du JDK, d'une bibliothèque ou d'un invariant violé : ce n'est pas la faute du client.
     * Réponse 500 avec une référence, et pile complète dans le journal sous cette référence (jamais la pile ni le
     * message interne dans la réponse). Les exceptions standard de Spring MVC sont relancées telles quelles pour garder
     * leur traitement habituel (voir {@link #estGereeParSpringMvc}).
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> erreurInterne(Exception e) throws Exception {
        if (estGereeParSpringMvc(e)) {
            throw e;
        }
        String reference = UUID.randomUUID().toString().substring(0, 8);
        log.error("Erreur interne (référence {})", reference, e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", "Erreur interne (référence " + reference + ")", "reference", reference));
    }

    /**
     * Exceptions que Spring MVC traduit lui-même en 4xx/5xx ({@code DefaultHandlerExceptionResolver}) : 404 de route,
     * 405, 415, paramètre manquant ou mal typé, corps JSON illisible (valeur d'énumération inconnue…),
     * {@code ResponseStatusException}, connexion du client fermée.
     */
    private static boolean estGereeParSpringMvc(Exception e) {
        return e instanceof ErrorResponse
                || e instanceof HttpMessageConversionException
                || e instanceof TypeMismatchException
                || e instanceof BindException
                || e instanceof AsyncRequestNotUsableException;
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> validation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + ": " + err.getDefaultMessage())
                .findFirst()
                .orElse("Requête invalide");
        return ResponseEntity.badRequest().body(Map.of("error", message, "code", "INVALIDE"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, String>> tropGros(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of("error", "Fichier trop volumineux"));
    }
}
