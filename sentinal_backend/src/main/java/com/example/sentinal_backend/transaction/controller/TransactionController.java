package com.example.sentinal_backend.transaction.controller;

import com.example.sentinal_backend.transaction.dto.request.TransactionRequest;
import com.example.sentinal_backend.transaction.dto.response.TransactionResponse;
import com.example.sentinal_backend.transaction.model.Transaction;
import com.example.sentinal_backend.transaction.model.TransactionStatus;
import com.example.sentinal_backend.transaction.service.TransactionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;

@RestController
@RequestMapping("/api/transactions")
@RequiredArgsConstructor
public class TransactionController {

    private final TransactionService transactionService;

    @PostMapping("/analyze")
    @PreAuthorize("hasAnyRole('ANALYST', 'ADMIN')")
    public ResponseEntity<TransactionResponse> analyzeTransaction(
            @Valid @RequestBody TransactionRequest request,
            Principal principal
    ) {
        Transaction processed = transactionService.processAndAnalyze(request, principal.getName());
        TransactionStatus status = processed.getStatus();

        if (status == TransactionStatus.PENDING) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(new TransactionResponse(
                    processed.getId(),
                    status.name(),
                    "Transaction accepted for asynchronous analysis."
            ));
        }

        return ResponseEntity.ok(new TransactionResponse(
                processed.getId(),
                status.name(),
                resolveTerminalMessage(processed)
        ));
    }

    private String resolveTerminalMessage(Transaction processed) {
        String failureReason = processed.getFailureReason();
        if (failureReason != null && !failureReason.isBlank()) {
            return failureReason;
        }
        return switch (processed.getStatus()) {
            case FRAUD_FLAGGED -> "Transaction flagged as suspected fraud.";
            case DENIED -> "Transaction denied by policy.";
            case APPROVED -> "Transaction approved.";
            case PENDING -> "Transaction accepted for asynchronous analysis.";
        };
    }
}
