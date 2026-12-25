plugins {
    id("kodex.jvm")
}

dependencies {
    api(project(":rpc-protocol"))
    implementation(project(":auth"))
    implementation(project(":environment-host"))
    implementation(project(":environment-protocol"))
    implementation(project(":eventing-contract"))
    implementation(project(":provider-catalog"))
    implementation(project(":shell"))
    implementation(project(":terminal"))
    implementation(project(":agent-session"))
    implementation(project(":agent-schedule-contract"))
}
