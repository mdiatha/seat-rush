package com.seatrush.payment;

/**
 * What we know after asking the provider to charge.
 *
 * <p>{@link Unknown} matters most: a timeout does NOT mean the charge failed. The
 * provider may have taken the money and only the response got lost. Treating Unknown
 * as Declined is how real systems double-charge people or give away paid seats.
 */
public sealed interface ChargeOutcome {

    record Succeeded(String chargeId) implements ChargeOutcome {
    }

    record Declined(String chargeId, String reason) implements ChargeOutcome {
    }

    record Unknown(String reason) implements ChargeOutcome {
    }
}
