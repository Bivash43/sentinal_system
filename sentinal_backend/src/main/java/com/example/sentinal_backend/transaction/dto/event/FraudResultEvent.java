package com.example.sentinal_backend.transaction.dto.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class FraudResultEvent {

    private String transactionId;

    @JsonProperty("is_fraud")
    private Integer isFraud;

    private Double confidence;
}
