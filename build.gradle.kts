plugins { kotlin("jvm") version "2.3.0"; application }
dependencies { implementation("com.google.ai.edge.litertlm:litertlm-jvm:${property("lv")}") }
application { mainClass.set("LabKt"); applicationDefaultJvmArgs = listOf("-Xmx2g") }
kotlin { jvmToolchain(21) }
