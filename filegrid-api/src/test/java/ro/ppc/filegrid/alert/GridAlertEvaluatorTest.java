package ro.ppc.filegrid.alert;

import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.alert.GridAlertEvaluator.Level;

import static org.assertj.core.api.Assertions.assertThat;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.OVERCURRENT;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.VOLTAGE;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.assessFaultCluster;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.assessHigh;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.assessLow;
import static ro.ppc.filegrid.alert.GridAlertEvaluator.assessShare;

class GridAlertEvaluatorTest {

    @Test
    void voltageShareFiresOnAbsoluteThresholdWhenBaselineIsClean() {
        assertThat(assessShare(200, 12, 10_000, 50, VOLTAGE)).isEqualTo(Level.WARNING);   // 6 % vs 0.5 %
        assertThat(assessShare(200, 40, 10_000, 50, VOLTAGE)).isEqualTo(Level.CRITICAL);  // 20 %
        assertThat(assessShare(200, 6, 10_000, 50, VOLTAGE)).isEqualTo(Level.NONE);       // 3 %
    }

    @Test
    void noisyRegionNeedsThreeTimesItsOwnBaseline() {
        // Dobrogea-like: 3.5 % of readings are always sagging.
        assertThat(assessShare(400, 24, 20_000, 700, VOLTAGE)).isEqualTo(Level.NONE);     // 6 % < 3 × 3.5 %
        assertThat(assessShare(400, 48, 20_000, 700, VOLTAGE)).isEqualTo(Level.WARNING);  // 12 % ≥ 10.5 %
    }

    @Test
    void tooFewReadingsOrBadReadingsNeverAlert() {
        assertThat(assessShare(10, 10, 0, 0, VOLTAGE)).isEqualTo(Level.NONE);   // window too small
        assertThat(assessShare(40, 2, 0, 0, OVERCURRENT)).isEqualTo(Level.NONE); // below minBad (3)
        assertThat(assessShare(40, 3, 0, 0, OVERCURRENT)).isEqualTo(Level.WARNING);
    }

    @Test
    void readingsLowOnlyWhenOtherRegionsAreNormal() {
        assertThat(assessLow(30, 100, true)).isEqualTo(Level.WARNING);
        assertThat(assessLow(5, 100, true)).isEqualTo(Level.CRITICAL);
        assertThat(assessLow(5, 100, false)).isEqualTo(Level.NONE);   // everyone dropped: platform issue (admin)
        assertThat(assessLow(0, 10, true)).isEqualTo(Level.NONE);     // not enough history
        assertThat(assessLow(80, 100, true)).isEqualTo(Level.NONE);
    }

    @Test
    void readingsHighAtMoreThanThreeTimesNormal() {
        assertThat(assessHigh(1000, 100)).isEqualTo(Level.WARNING);  // storm 10×
        assertThat(assessHigh(250, 100)).isEqualTo(Level.NONE);
        assertThat(assessHigh(500, 10)).isEqualTo(Level.NONE);
    }

    @Test
    void faultClusterUsesMaxOfFiveAndThreeTimesUsual() {
        assertThat(assessFaultCluster(4, 0)).isEqualTo(Level.NONE);
        assertThat(assessFaultCluster(5, 0)).isEqualTo(Level.WARNING);
        assertThat(assessFaultCluster(10, 0)).isEqualTo(Level.CRITICAL);
        assertThat(assessFaultCluster(8, 4)).isEqualTo(Level.NONE);      // threshold 12
        assertThat(assessFaultCluster(12, 4)).isEqualTo(Level.WARNING);
    }
}
