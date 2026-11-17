package com.opcproxy.opcda;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpcItemMetadataMapperTest {

    @Test
    void apply_description_string() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_DESCRIPTION, "Уровень топлива, %");
        assertEquals("Уровень топлива, %", b.build().description());
    }

    @Test
    void apply_blank_description_ignored() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_DESCRIPTION, "   ");
        assertNull(b.build().description());
    }

    @Test
    void apply_canonical_type_from_number() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_DATATYPE, 5);   // VT_R8
        assertEquals(Short.valueOf((short) 5), b.build().canonicalVariantType());
    }

    @Test
    void apply_eu_range_string_coercion() {
        // Некоторые серверы отдают EU как BSTR — маппер должен распарсить
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_HIGH_EU, "100.0")
                .apply(OpcItemMetadataMapper.PROP_LOW_EU, "0");
        ItemMetadata m = b.build();
        assertEquals(100.0, m.highEU());
        assertEquals(0.0, m.lowEU());
        assertTrue(m.hasEURange());
    }

    @Test
    void apply_access_rights_mask() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_ACCESS_RIGHTS, 3);   // readable+writable
        ItemMetadata m = b.build();
        assertTrue(m.isReadable());
        assertTrue(m.isWritable());
    }

    @Test
    void apply_scan_rate_long() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_SCAN_RATE, 1000L);
        assertEquals(Long.valueOf(1000L), b.build().scanRateMs());
    }

    @Test
    void unknown_property_ignored() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(999, "whatever");
        assertEquals(ItemMetadata.EMPTY, b.build());
    }

    @Test
    void all_empty_returns_EMPTY() {
        var b = new OpcItemMetadataMapper.Builder();
        assertSame(ItemMetadata.EMPTY, b.build());
    }

    @Test
    void broken_number_is_null_not_throw() {
        var b = new OpcItemMetadataMapper.Builder()
                .apply(OpcItemMetadataMapper.PROP_HIGH_EU, "not-a-number");
        assertNull(b.build().highEU());
    }
}