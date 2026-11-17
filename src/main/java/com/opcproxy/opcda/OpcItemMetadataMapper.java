package com.opcproxy.opcda;

/**
 * Маппер «ID свойства + unwrapped-значение → поле {@link ItemMetadata}».
 *
 * <p>Отделён от {@link OpcDaClient#readItemMetadata}, чтобы unit-тестировать
 * конвертацию без DCOM. Входные {@code value} — уже после
 * {@link OpcDaValues#unwrapVariant} (то есть {@code String/Number/Boolean/JIString→String}).
 *
 * <p>Типы могут прийти разными — серверы вольны отдавать {@code VT_BSTR}
 * где спецификация подразумевает число. Маппер — толерантный:
 * {@code "100.0"} → {@code Double}, {@code "true"} → {@code Boolean}; на
 * нераспознанном — просто не заполняет поле.
 */
public final class OpcItemMetadataMapper {

    public static final int PROP_DESCRIPTION  = 1;
    public static final int PROP_DATATYPE     = 2;
    public static final int PROP_ACCESS_RIGHTS = 3;
    public static final int PROP_SCAN_RATE    = 4;
    public static final int PROP_EU_UNITS     = 6;
    public static final int PROP_HIGH_EU      = 100;
    public static final int PROP_LOW_EU       = 101;

    private OpcItemMetadataMapper() {}

    /** Mut-mutable builder для пошагового заполнения из разных свойств. */
    public static final class Builder {
        private String description;
        private Short canonicalVariantType;
        private Long scanRateMs;
        private Integer accessRights;
        private String euUnits;
        private Double highEU;
        private Double lowEU;

        public Builder apply(int propId, Object value) {
            if (value == null) return this;
            switch (propId) {
                case PROP_DESCRIPTION   -> description = asString(value);
                case PROP_DATATYPE      -> canonicalVariantType = asShort(value);
                case PROP_ACCESS_RIGHTS -> accessRights = asInteger(value);
                case PROP_SCAN_RATE     -> scanRateMs = asLong(value);
                case PROP_EU_UNITS      -> euUnits = asString(value);
                case PROP_HIGH_EU       -> highEU = asDouble(value);
                case PROP_LOW_EU        -> lowEU = asDouble(value);
                default -> { /* чужое свойство — игнорируем */ }
            }
            return this;
        }

        public ItemMetadata build() {
            if (description == null && canonicalVariantType == null
                    && scanRateMs == null && accessRights == null
                    && euUnits == null && highEU == null && lowEU == null) {
                return ItemMetadata.EMPTY;
            }
            return new ItemMetadata(description, canonicalVariantType, scanRateMs,
                    accessRights, euUnits, highEU, lowEU);
        }
    }

    // ---- coercion helpers (package-private для тестов) ----

    static String asString(Object v) {
        if (v == null) return null;
        String s = v.toString().trim();
        if (s.isBlank()) return null;

        // Фильтр мусорных описаний: некоторые OPC DA серверы (например, Matrikon)
        // возвращают числовой код (тип данных) вместо строкового описания.
        // Игнорируем строки, состоящие только из цифр (длина до 4 символов).
        if (s.matches("^\\d{1,4}$")) {
            return null;
        }

        // Обрезаем, чтобы не превысить лимит колонки БД (1024)
        if (s.length() > 1000) {
            s = s.substring(0, 1000) + "...";
        }
        return s;
    }
    static Short asShort(Object v) {
        if (v instanceof Number n) return n.shortValue();
        if (v instanceof String s) try { return Short.parseShort(s.trim()); } catch (Exception ignore) {}
        return null;
    }

    static Integer asInteger(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) try { return Integer.parseInt(s.trim()); } catch (Exception ignore) {}
        return null;
    }

    static Long asLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) try { return Long.parseLong(s.trim()); } catch (Exception ignore) {}
        return null;
    }

    static Double asDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof String s) try { return Double.parseDouble(s.trim()); } catch (Exception ignore) {}
        return null;
    }
}