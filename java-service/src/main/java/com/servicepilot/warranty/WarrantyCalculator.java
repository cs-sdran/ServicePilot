package com.servicepilot.warranty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

import com.servicepilot.BusinessTime;

public final class WarrantyCalculator {

    public Evaluation evaluate(Instant deliveredAt, Integer termMonths, LocalDate evaluatedOn) {
        Objects.requireNonNull(evaluatedOn, "evaluatedOn");

        if (deliveredAt == null) {
            return new Evaluation(Status.UNDETERMINED, null, null, evaluatedOn,
                    ReasonCode.SIGNATURE_DATE_MISSING);
        }

        LocalDate signedOn = deliveredAt.atZone(BusinessTime.SHANGHAI).toLocalDate();
        if (evaluatedOn.isBefore(signedOn)) {
            return new Evaluation(Status.UNDETERMINED, signedOn, null, evaluatedOn,
                    ReasonCode.SIGNATURE_NOT_EFFECTIVE);
        }
        if (termMonths == null || termMonths < 0) {
            return new Evaluation(Status.UNDETERMINED, signedOn, null, evaluatedOn,
                    ReasonCode.WARRANTY_RULE_UNAVAILABLE);
        }

        LocalDate expiresOn = signedOn.plusMonths(termMonths);
        Status status = evaluatedOn.isAfter(expiresOn) ? Status.OUT_OF_WARRANTY : Status.IN_WARRANTY;
        return new Evaluation(status, signedOn, expiresOn, evaluatedOn, null);
    }

    public enum Status {
        IN_WARRANTY, OUT_OF_WARRANTY, UNDETERMINED
    }

    public enum ReasonCode {
        SIGNATURE_DATE_MISSING, SIGNATURE_NOT_EFFECTIVE, WARRANTY_RULE_UNAVAILABLE
    }

    public record Evaluation(
            Status status,
            LocalDate signedOn,
            LocalDate expiresOn,
            LocalDate evaluatedOn,
            ReasonCode reasonCode
    ) {}
}
