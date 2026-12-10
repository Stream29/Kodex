plugins {
    id("kodex.product-test-lanes")
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.shadow) apply false
}

// Only actual kRPC consumers apply kodex.krpc-utils-patch.
