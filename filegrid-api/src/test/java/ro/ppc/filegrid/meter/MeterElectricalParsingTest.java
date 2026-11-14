package ro.ppc.filegrid.meter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class MeterElectricalParsingTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsPeakPhaseCurrentAndMinimumPowerFactor() throws Exception {
        BigDecimal[] r = MeterIngestService.electrical(mapper.readTree("""
                [{"t":0,"i":[3.1,2.9,3.4],"pf":0.95},{"t":1,"i":[3.0,58.27,3.2],"pf":0.871},{"t":2,"i":[1,1,1],"pf":0.99}]"""));
        assertThat(r[0]).isEqualByComparingTo("58.27");
        assertThat(r[1]).isEqualByComparingTo("0.871");
    }

    @Test
    void missingOrMalformedSamplesGiveNullsNotErrors() throws Exception {
        assertThat(MeterIngestService.electrical(mapper.readTree("null"))).containsExactly(null, null);
        assertThat(MeterIngestService.electrical(mapper.missingNode())).containsExactly(null, null);
        BigDecimal[] r = MeterIngestService.electrical(mapper.readTree("""
                [{"i":"x","pf":"y"},{"i":[-5, "7", 1e9]},{"pf":1.7},{"i":[2.5]}]"""));
        assertThat(r[0]).isEqualByComparingTo("2.50");
        assertThat(r[1]).isNull();
    }
}
