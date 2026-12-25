package cn.ogay.wta.input;

import cn.ogay.wta.input.ITouchPulse;

/** A privilege boundary with no shell, device, file path, account or event parameters. */
oneway interface ITouchCounter {
    void start(ITouchPulse target) = 1;
    void stop() = 2;
    // Reserved Shizuku UserService teardown transaction.
    void destroy() = 16777114;
}
