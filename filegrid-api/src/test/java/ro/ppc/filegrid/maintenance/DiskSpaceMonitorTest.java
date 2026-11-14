package ro.ppc.filegrid.maintenance;

import org.junit.jupiter.api.Test;
import ro.ppc.filegrid.maintenance.DiskSpaceMonitor.Level;

import static org.assertj.core.api.Assertions.assertThat;

class DiskSpaceMonitorTest {

    @Test
    void thresholds() {
        assertThat(DiskSpaceMonitor.assess(50, 100)).isEqualTo(Level.OK);
        assertThat(DiskSpaceMonitor.assess(14, 100)).isEqualTo(Level.WARNING);
        assertThat(DiskSpaceMonitor.assess(4, 100)).isEqualTo(Level.CRITICAL);
        assertThat(DiskSpaceMonitor.assess(0, 0)).isEqualTo(Level.OK); // unknown filesystem: don't page
    }
}
