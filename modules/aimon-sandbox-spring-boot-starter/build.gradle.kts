plugins {
    id("aimon.java-conventions")
    id("aimon.publishable")
}

dependencies {
    // `api`: a host that takes the starter takes the sandbox; its own beans implement the SPIs.
    api(project(":aimon-sandbox"))
    // `compileOnly`: the OpenSandbox provider is assembled only when it is on the classpath — a host with a provider
    // of its own adds no OpenSandbox client to its runtime.
    compileOnly(project(":aimon-sandbox-opensandbox"))

    implementation(libs.spring.boot.autoconfigure)
    implementation(libs.slf4j.api)

    // A starter that forgets these still works, but loses IDE completion for every `aimon.sandbox.*` key and the
    // auto-configuration filter metadata — aimon-core's `aimon.spring-starter` convention, inlined for one module.
    annotationProcessor(libs.spring.boot.configuration.processor)
    annotationProcessor(libs.spring.boot.autoconfigure.processor)

    testImplementation(project(":aimon-sandbox-opensandbox"))
    testImplementation(project(":aimon-sandbox-testkit"))
    testImplementation(libs.spring.boot.test)
    testRuntimeOnly(libs.slf4j.simple)
}
