package com.relay.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property 1 (Requirement 1.3; also 1.7, 1.8): the validator accepts exactly the positive decimals
 * with at most two fractional digits, requires a non-blank invoice, treats the note as optional and
 * bounded, accepts overdue dates, and rejects unknown vendors and invalid rails, each reported
 * under the field that caused it. Parameterized matrix, no database.
 */
class DraftValidatorMatrixTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final DraftValidator validator = new DraftValidator();

    private ObjectNode body() {
        ObjectNode n = JSON.createObjectNode();
        n.put("vendorCode", "PACIFIC_EQUIPMENT");
        n.put("invoiceNumber", "INV-1");
        n.put("amount", "100.00");
        n.put("rail", "ACH");
        n.put("dueDate", "2030-01-15");
        return n;
    }

    // ------------------------------------------------------------------ amounts

    @ParameterizedTest(name = "accepts amount \"{0}\" as {1}")
    @CsvSource({"0.01,0.01", "1,1.00", "10.5,10.50", "100.00,100.00", "9946.86,9946.86", "  25.10 ,25.10",
            "999999999999.99,999999999999.99"})
    void positiveAmountsWithAtMostTwoDecimalsAreAcceptedWithScaleTwo(String amount, String expected) {
        ObjectNode b = body().put("amount", amount);
        DraftValidator.Result r = validator.validate(b);
        assertTrue(r.valid(), r.fieldErrors().toString());
        assertEquals(new BigDecimal(expected), r.draft().amount());
    }

    @ParameterizedTest(name = "accepts numeric JSON amount {0}")
    @ValueSource(doubles = {0.01, 12.5, 4200.0})
    void numericJsonAmountsAreAccepted(double amount) {
        ObjectNode b = body();
        b.put("amount", BigDecimal.valueOf(amount));
        assertTrue(validator.validate(b).valid());
    }

    @ParameterizedTest(name = "rejects amount \"{0}\"")
    @ValueSource(strings = {"0", "0.00", "-0.01", "-5", "-100.00", "10.123", "0.001", "1.005", "abc", "12abc",
            "1,000.00", "$10.00", "NaN", "Infinity", "", "   ", "1000000000000.00"})
    void zeroNegativeOverPreciseNonNumericAndOutOfRangeAmountsAreRejectedOnAmount(String amount) {
        DraftValidator.Result r = validator.validate(body().put("amount", amount));
        assertEquals(Set.of("amount"), r.fieldErrors().keySet(), amount);
        assertNull(r.draft());
    }

    @Test
    void missingOrNullAmountIsRejectedOnAmount() {
        ObjectNode missing = body();
        missing.remove("amount");
        assertEquals(Set.of("amount"), validator.validate(missing).fieldErrors().keySet());
        ObjectNode nullAmount = body();
        nullAmount.putNull("amount");
        assertEquals(Set.of("amount"), validator.validate(nullAmount).fieldErrors().keySet());
    }

    // ------------------------------------------------------------------ invoice number

    @ParameterizedTest(name = "rejects invoice \"{0}\"")
    @ValueSource(strings = {"", " ", "   ", "\t", "\n \t"})
    void blankAndWhitespaceOnlyInvoiceNumbersAreRejectedOnInvoiceNumber(String invoice) {
        DraftValidator.Result r = validator.validate(body().put("invoiceNumber", invoice));
        assertEquals(Set.of("invoiceNumber"), r.fieldErrors().keySet());
    }

    @Test
    void missingInvoiceNumberIsRejectedAndInvoiceIsTrimmedWhenAccepted() {
        ObjectNode missing = body();
        missing.remove("invoiceNumber");
        assertEquals(Set.of("invoiceNumber"), validator.validate(missing).fieldErrors().keySet());
        DraftValidator.Result ok = validator.validate(body().put("invoiceNumber", "  inv-007  "));
        assertTrue(ok.valid());
        assertEquals("inv-007", ok.draft().invoiceNumber(), "leading zeros and case are preserved, edges trimmed");
    }

    // ------------------------------------------------------------------ note, due date

    @Test
    void noteIsOptionalAndBoundedAt500CharactersAfterTrimming() {
        assertTrue(validator.validate(body()).valid());
        DraftValidator.Result blank = validator.validate(body().put("note", "   "));
        assertTrue(blank.valid());
        assertNull(blank.draft().note(), "a blank note is stored as absent");
        assertTrue(validator.validate(body().put("note", "x".repeat(500))).valid());
        assertTrue(validator.validate(body().put("note", "  " + "x".repeat(500) + "  ")).valid());
        for (String oversized : new String[] {"x".repeat(501), " " + "x".repeat(501) + " ", "x".repeat(5000)}) {
            assertEquals(Set.of("note"), validator.validate(body().put("note", oversized)).fieldErrors().keySet());
        }
    }

    @ParameterizedTest(name = "accepts due date {0}")
    @ValueSource(strings = {"2030-01-15", "2020-01-01", "1999-12-31", "2024-02-29"})
    void pastAndFutureDueDatesAreAccepted(String due) {
        assertTrue(validator.validate(body().put("dueDate", due)).valid());
    }

    @ParameterizedTest(name = "rejects due date \"{0}\"")
    @ValueSource(strings = {"not-a-date", "2030-13-01", "2023-02-29", "15/01/2030", ""})
    void malformedDueDatesAreRejectedOnDueDate(String due) {
        assertEquals(Set.of("dueDate"), validator.validate(body().put("dueDate", due)).fieldErrors().keySet());
    }

    // ------------------------------------------------------------------ vendor, rail

    @ParameterizedTest(name = "rejects vendor \"{0}\"")
    @ValueSource(strings = {"ACME_UNKNOWN", "pacific equipment", "", " "})
    void unknownOrBlankVendorsAreRejectedOnVendorCode(String vendor) {
        assertEquals(Set.of("vendorCode"), validator.validate(body().put("vendorCode", vendor)).fieldErrors().keySet());
    }

    @ParameterizedTest(name = "rejects rail \"{0}\"")
    @ValueSource(strings = {"CARRIER", "CHECK", "", "ACH,WIRE", "RTP"})
    void invalidRailsAreRejectedOnRail(String rail) {
        assertEquals(Set.of("rail"), validator.validate(body().put("rail", rail)).fieldErrors().keySet());
    }

    @ParameterizedTest(name = "accepts rail \"{0}\"")
    @ValueSource(strings = {"ACH", "WIRE", "ach", " wire "})
    void validRailsAreAcceptedCaseInsensitively(String rail) {
        DraftValidator.Result r = validator.validate(body().put("rail", rail));
        assertTrue(r.valid());
        assertEquals(rail.trim().toUpperCase(), r.draft().rail());
    }

    @Test
    void everyBadFieldIsReportedAtOnceUnderItsOwnKey() {
        ObjectNode b = JSON.createObjectNode();
        b.put("vendorCode", "NOPE").put("invoiceNumber", " ").put("amount", "-1").put("rail", "X").put("dueDate", "x")
                .put("note", "n".repeat(501));
        Map<String, String> errors = validator.validate(b).fieldErrors();
        assertEquals(Set.of("vendorCode", "invoiceNumber", "amount", "rail", "dueDate", "note"), errors.keySet());
    }
}
