package com.servicepilot.order;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

import com.servicepilot.web.BusinessResourceId;

record OrderListCursor(LocalDateTime placedAtUtc, BigInteger orderId) {

    private static final Pattern FORMAT = Pattern.compile(
            "([0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,6})?)Z~([1-9][0-9]{0,19})");

    static OrderListCursor parse(String value) {
        var parts = FORMAT.matcher(value);
        if (!parts.matches()) {
            throw new IllegalArgumentException("Invalid order cursor");
        }
        try {
            var time = LocalDateTime.parse(parts.group(1));
            if (time.getYear() < 1000) {
                throw new IllegalArgumentException("Invalid order cursor timestamp");
            }
            var id = BusinessResourceId.parse(parts.group(2))
                    .orElseThrow(() -> new IllegalArgumentException("Invalid order cursor ID"));
            return new OrderListCursor(time, id);
        } catch (DateTimeParseException failure) {
            throw new IllegalArgumentException("Invalid order cursor timestamp", failure);
        }
    }

    String encode() {
        return placedAtUtc.toInstant(ZoneOffset.UTC) + "~" + orderId;
    }
}
