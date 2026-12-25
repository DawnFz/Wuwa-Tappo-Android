# Project-specific R8 rules. Keep rules for serialized network models when they
# are introduced in Phase 1.

# Instantiated by name in separate user-authorized processes.
-keep class cn.ogay.wta.input.TouchReader { public <init>(); }
-keep class cn.ogay.wta.input.RootTouchService { public <init>(); }
