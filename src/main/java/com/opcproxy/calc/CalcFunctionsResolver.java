package com.opcproxy.calc;

import java.time.Instant;
import java.util.Map;

public final class CalcFunctionsResolver {

    private final CalcFunctions delegate;
    private final Map<String, String> aliasToTag;

    public CalcFunctionsResolver(CalcFunctions delegate, Map<String, String> aliasToTag) {
        this.delegate = delegate;
        this.aliasToTag = aliasToTag != null ? aliasToTag : Map.of();
    }

    public double abs(double v)                       { return delegate.abs(v); }
    public double min(double a, double b)             { return delegate.min(a, b); }
    public double max(double a, double b)             { return delegate.max(a, b); }
    public double round(double v)                     { return delegate.round(v); }
    public double round(double v, int digits)         { return delegate.round(v, digits); }
    public boolean xor(boolean a, boolean b)          { return delegate.xor(a, b); }

    public String  quality(String arg)     { return delegate.quality(resolve(arg)); }
    public boolean isGood(String arg)      { return delegate.isGood(resolve(arg)); }
    public boolean isBad(String arg)       { return delegate.isBad(resolve(arg)); }
    public boolean isUncertain(String arg) { return delegate.isUncertain(resolve(arg)); }
    public Instant timestamp(String arg)   { return delegate.timestamp(resolve(arg)); }

    private String resolve(String arg) {
        if (arg == null) return null;
        return aliasToTag.getOrDefault(arg, arg);
    }
}