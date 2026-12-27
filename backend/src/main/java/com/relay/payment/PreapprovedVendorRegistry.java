package com.relay.payment;

import java.util.List;
import java.util.Optional;

/**
 * Seeded, read-only Preapproved Vendor list (Requirement 1.4): submission accepts only these
 * vendor codes, and no vendor creation or mutation exists in the MVP. Vendor identity is a
 * code-level constant list of exactly twelve vendors (Requirement 1.9); the display name is captured
 * immutably onto each payment revision at submit time.
 */
public final class PreapprovedVendorRegistry {

    public record Vendor(String code, String name) {
    }

    private static final List<Vendor> VENDORS = List.of(
            new Vendor("PACIFIC_EQUIPMENT", "Pacific Equipment"),
            new Vendor("WEST_COAST_MATERIALS", "West Coast Materials"),
            new Vendor("COASTAL_LOGISTICS", "Coastal Logistics"),
            new Vendor("SUMMIT_ELECTRICAL", "Summit Electrical"),
            new Vendor("HARBOR_CONCRETE", "Harbor Concrete"),
            new Vendor("VISTA_PLUMBING", "Vista Plumbing"),
            new Vendor("CANYON_STEEL", "Canyon Steel"),
            new Vendor("MESA_SURVEYING", "Mesa Surveying"),
            new Vendor("UNION_SUPPLY", "Union Supply"),
            new Vendor("ATLAS_CRANE", "Atlas Crane"),
            new Vendor("MISSION_GLASS", "Mission Glass"),
            new Vendor("NORTHSTAR_ELECTRIC", "Northstar Electric"));

    private PreapprovedVendorRegistry() {
    }

    public static List<Vendor> vendors() {
        return VENDORS;
    }

    public static Optional<Vendor> byCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        String trimmed = code.trim();
        return VENDORS.stream().filter(v -> v.code().equals(trimmed)).findFirst();
    }
}
