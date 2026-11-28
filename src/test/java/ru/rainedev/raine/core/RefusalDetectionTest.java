package ru.rainedev.raine.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RefusalDetectionTest {

    @Test
    void recognisesProviderRefusal() {
        assertTrue(LifeLoop.refusal("The prompt could not be submitted. The prompt contains sensitive "
                + "words that violate Google's Generative AI Prohibited Use policy."));
    }

    @Test
    void normalThoughtsAreNotRefusals() {
        assertFalse(LifeLoop.refusal("пойду посмотрю мемы"));
        assertFalse(LifeLoop.refusal(""));
        assertFalse(LifeLoop.refusal(null));
    }
}
