package ru.rainedev.raine.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import org.junit.jupiter.api.Test;

class SimilarityInvalidVectorTest {
    @Test void invalidVectorsAreNotRelated() {
        assertEquals(0, Similarity.cosine(new double[] {0}, new double[] {1}));
        assertEquals(0, Similarity.cosine(new double[] {Double.NaN}, new double[] {1}));
    }
}
