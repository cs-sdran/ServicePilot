package com.servicepilot.warranty;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Service
@Profile("mysql")
public class WarrantyQueryService {

    private final WarrantyOrderItemMapper mapper;
    private final WarrantyCalculator calculator = new WarrantyCalculator();

    public WarrantyQueryService(WarrantyOrderItemMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<Result> findForCustomer(
            String orderNo, BigInteger orderItemId, BigInteger authorizedCustomerId, LocalDate evaluatedOn
    ) {
        Objects.requireNonNull(evaluatedOn, "evaluatedOn");
        return mapper.findForCustomer(orderNo, orderItemId, authorizedCustomerId).map(inputs -> {
            Instant deliveredAt = inputs.deliveredAtUtc() == null
                    ? null : inputs.deliveredAtUtc().toInstant(ZoneOffset.UTC);
            WarrantyCalculator.Evaluation evaluation = calculator.evaluate(deliveredAt, inputs.termMonths(), evaluatedOn);
            Rule rule = inputs.policyCode() == null
                    ? null : new Rule(inputs.policyCode(), inputs.policyVersion(), inputs.termMonths(), inputs.sourceRef());
            return new Result(inputs.orderItemId(), evaluation, rule);
        });
    }

    public record Result(BigInteger orderItemId, WarrantyCalculator.Evaluation evaluation, Rule rule) {}

    public record Rule(String policyCode, long version, int termMonths, String sourceRef) {}
}
