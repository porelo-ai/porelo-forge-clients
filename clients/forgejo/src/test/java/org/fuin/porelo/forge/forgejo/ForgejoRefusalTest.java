package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

/** A refusal a caller's test makes is judged as the client judges Forgejo's own. */
class ForgejoRefusalTest {

    // Prevents a caller's test from making a refusal the client could never throw.
    @Test
    void aRefusalIsJudgedByItsStatus() {
        assertThat(ForgejoException.refused(422, "Validation Failed").kind())
                .isEqualTo(FailureKind.REFUSED);
        assertThat(ForgejoException.refused(404, "Not Found").kind())
                .isEqualTo(FailureKind.NOT_FOUND);
        assertThat(ForgejoException.refused(401, "token is required").kind())
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(ForgejoException.refused(409, "Conflict").status()).isEqualTo(409);
        assertThat(ForgejoException.refused(503, "Service Unavailable").kind())
                .isEqualTo(FailureKind.UNAVAILABLE);
        assertThatIllegalArgumentException().isThrownBy(() -> ForgejoException.refused(200, "OK"));
    }
}
