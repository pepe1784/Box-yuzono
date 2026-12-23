# ProGuard rules for TWbox (X/Twitter extension).
# No extra keep rules: the extension talks to FxTwitter over OkHttp and
# parses JSON with kotlinx.serialization, both handled by the common rules.
# FxTwitter response models and the retry interceptor are kept through the
# serialization rules and the standard OkHttp/Interceptor setup.
