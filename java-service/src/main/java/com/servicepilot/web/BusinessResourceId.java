package com.servicepilot.web;

import java.math.BigInteger;
import java.util.Optional;
import java.util.regex.Pattern;

public final class BusinessResourceId {

    private static final Pattern DECIMAL_ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");

    private BusinessResourceId() {}

    public static Optional<BigInteger> parse(String value) {
        if (value == null || !DECIMAL_ID.matcher(value).matches()) {
            return Optional.empty();
        }
        BigInteger id = new BigInteger(value);
        return id.compareTo(MAX_ID) <= 0 ? Optional.of(id) : Optional.empty();
    }
}
