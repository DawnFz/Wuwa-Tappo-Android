package cn.ogay.wta.input;

/** No raw event, coordinate, timestamp or key can cross this interface. */
oneway interface ITouchPulse {
    void ready();
    void down();
    void unavailable();
}
