-- -----------------------------------------------------------------------------
-- Electrical quantities extracted from each meter reading's samples, so the
-- grid (dispatch) alerts can watch currents and power factor, not only kWh/V.
-- Nullable: basic meters / older readings may not carry samples.
-- -----------------------------------------------------------------------------
ALTER TABLE meter_readings
    ADD COLUMN max_current_a    NUMERIC(8,2),
    ADD COLUMN min_power_factor NUMERIC(4,3);
