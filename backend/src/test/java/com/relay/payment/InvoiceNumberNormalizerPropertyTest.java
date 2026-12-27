package com.relay.payment;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Property 2 (Requirements 2.4, 2.5): normalization is idempotent; whitespace-padded and
 * case-variant spellings of one invoice number share a normalized form; leading-zero and
 * punctuation variants never do. At least 100 tries per property (jqwik.properties sets 200).
 */
class InvoiceNumberNormalizerPropertyTest {

    /** Arbitrary text including non-ASCII, control characters, and whitespace edges. */
    @Provide
    Arbitrary<String> anyText() {
        return Arbitraries.strings().ofMaxLength(40);
    }

    /** Invoice-like cores: ASCII letters, digits, and punctuation, with no surrounding whitespace. */
    @Provide
    Arbitrary<String> cores() {
        return Arbitraries.strings().withChars("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_./#")
                .ofMinLength(1).ofMaxLength(20);
    }

    @Provide
    Arbitrary<String> padding() {
        return Arbitraries.strings().withChars(' ', '\t', '\n', '\r').ofMaxLength(4);
    }

    @Property
    boolean normalizationIsIdempotent(@ForAll("anyText") String s) {
        String once = InvoiceNumberNormalizer.normalize(s);
        return InvoiceNumberNormalizer.normalize(once).equals(once);
    }

    @Property
    boolean normalizationIsIdempotentOnPaddedInvoiceLikeText(@ForAll("padding") String left,
                                                             @ForAll("cores") String core,
                                                             @ForAll("padding") String right) {
        String once = InvoiceNumberNormalizer.normalize(left + core + right);
        return InvoiceNumberNormalizer.normalize(once).equals(once);
    }

    @Property
    void whitespaceAndCaseVariantsShareOneNormalizedForm(@ForAll("padding") String left,
                                                         @ForAll("cores") String core,
                                                         @ForAll("padding") String right,
                                                         @ForAll long seed) {
        String variant = left + randomizeCase(core, new Random(seed)) + right;
        assertEquals(InvoiceNumberNormalizer.normalize(core), InvoiceNumberNormalizer.normalize(variant));
    }

    @Property
    void leadingZeroVariantsNeverShareAForm(@ForAll("cores") String core, @ForAll @IntRange(min = 1, max = 3) int zeros) {
        String zeroed = "0".repeat(zeros) + core;
        assertNotEquals(InvoiceNumberNormalizer.normalize(core), InvoiceNumberNormalizer.normalize(zeroed));
        // Leading zeros inside a digit run are preserved too (INV-01 is not INV-001).
        assertNotEquals(InvoiceNumberNormalizer.normalize("INV-" + core), InvoiceNumberNormalizer.normalize("INV-" + zeroed));
    }

    @Property
    void punctuationVariantsNeverShareAForm(@ForAll("cores") String core, @ForAll @IntRange(min = 0, max = 19) int at,
                                            @ForAll("punctuationChar") char punct) {
        int index = Math.min(at, core.length());
        String inserted = core.substring(0, index) + punct + core.substring(index);
        assertNotEquals(InvoiceNumberNormalizer.normalize(core), InvoiceNumberNormalizer.normalize(inserted));
        // Removing every punctuation mark from a core that has one also changes the form.
        String stripped = core.replaceAll("[\\-_./#]", "");
        if (!stripped.equals(core)) {
            assertNotEquals(InvoiceNumberNormalizer.normalize(core), InvoiceNumberNormalizer.normalize(stripped));
        }
    }

    @Property
    void distinctTrimmedCaseFoldedTextsStayDistinct(@ForAll("cores") String a, @ForAll("cores") String b) {
        boolean sameFold = a.toLowerCase().equals(b.toLowerCase());
        assertEquals(sameFold, InvoiceNumberNormalizer.normalize(a).equals(InvoiceNumberNormalizer.normalize(b)));
    }

    @Provide
    Arbitrary<Character> punctuationChar() {
        return Arbitraries.of('-', '_', '.', '/', '#');
    }

    private static String randomizeCase(String s, Random random) {
        StringBuilder out = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            out.append(random.nextBoolean() ? Character.toUpperCase(c) : Character.toLowerCase(c));
        }
        return out.toString();
    }

    @Example
    boolean nullNormalizesToEmpty() {
        return InvoiceNumberNormalizer.normalize(null).isEmpty();
    }
}
