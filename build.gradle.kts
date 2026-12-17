// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.kotlin.compose) apply false
  alias(libs.plugins.kotlin.serialization) apply false
  alias(libs.plugins.google.devtools.ksp) apply false
  alias(libs.plugins.secrets) apply false
  alias(libs.plugins.google.services) apply false
}

tasks.register("verifyCompliance") {
  group = "verification"
  description = "Verifies COMPLIANCE_LEDGER.md has zero TODOs, all DONE tests exist, no unapproved @Ignore annotations exist, and tool_parity.json aligns with RoleToolCatalog."

  doLast {
    val ledgerFile = file("COMPLIANCE_LEDGER.md")
    if (!ledgerFile.exists()) {
      throw GradleException("COMPLIANCE_LEDGER.md is missing.")
    }
    val parityFile = file("app/src/main/assets/tool_parity.json")
    if (!parityFile.exists()) {
      throw GradleException("app/src/main/assets/tool_parity.json is missing.")
    }
    val decisionsFile = file("DECISIONS.md")
    val decisionsText = if (decisionsFile.exists()) decisionsFile.readText() else ""

    val testRoot = file("app/src/test")
    val testFiles = if (testRoot.exists()) {
      testRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    } else emptyList()
    val testTextByName = testFiles.associate { it.nameWithoutExtension to it.readText() }

    val todoRows = mutableListOf<String>()
    val missingTests = mutableListOf<String>()
    val missingExcludedReasons = mutableListOf<String>()

    ledgerFile.readLines().forEach { line ->
      if (line.startsWith("|") && !line.startsWith("| ID ") && !line.startsWith("|---")) {
        val cols = line.split("|").map { it.trim() }
        if (cols.size >= 6) {
          val id = cols[1]
          val status = cols[3]
          val testRef = cols[5]
          when (status) {
            "TODO" -> todoRows.add(id)
            "DONE" -> {
              if (testRef.isBlank() || testRef == "pending") {
                missingTests.add("$id (no test listed)")
              } else {
                val className = testRef.substringBefore("#").trim()
                val methodName = testRef.substringAfter("#", "").trim()
                val body = testTextByName[className]
                if (body == null) {
                  missingTests.add("$id (test class $className not found)")
                } else if (methodName.isNotEmpty() && !body.contains(methodName)) {
                  missingTests.add("$id (test method $testRef not found)")
                }
              }
            }
            "EXCLUDED" -> {
              if (!decisionsText.contains(id)) {
                missingExcludedReasons.add(id)
              }
            }
          }
        }
      }
    }

    val ignoredTests = mutableListOf<String>()
    testFiles.forEach { tf ->
      val content = tf.readText()
      if (content.contains("@Ignore")) {
        ignoredTests.add(tf.name)
      }
    }

    val catalogFile = file("app/src/main/java/com/example/domain/models/RolePromptTemplate.kt")
    val catalogText = if (catalogFile.exists()) catalogFile.readText() else ""
    val specsFile = file("app/src/main/java/com/example/data/tools/RoleScopedToolExecutor.kt")
    val specsText = if (specsFile.exists()) specsFile.readText() else ""

    val parityJson = groovy.json.JsonSlurper().parse(parityFile) as Map<*, *>
    val entries = parityJson["tools"] as List<*>
    val missingFromCatalog = mutableListOf<String>()
    val missingContractTests = mutableListOf<String>()
    entries.forEach { raw ->
      val entry = raw as Map<*, *>
      val status = entry["status"]?.toString() ?: ""
      val id = entry["id"]?.toString() ?: ""
      if (status != "EXCLUDED") {
        val toolNames = (entry["toolNames"] as? List<*>)?.map { it.toString() }.orEmpty()
        toolNames.forEach { toolName ->
          val baseMatch = toolName == "mcp.list" || toolName == "mcp.call" || toolName == "skill.command"
          if (!baseMatch && !catalogText.contains("\"$toolName\"") && !specsText.contains("\"$toolName\"")) {
            missingFromCatalog.add("$id:$toolName")
          }
        }
        val contractTest = entry["contractTest"]?.toString().orEmpty()
        if (contractTest.isBlank()) {
          missingContractTests.add(id)
        } else {
          val cls = contractTest.substringBefore("#")
          val mtd = contractTest.substringAfter("#", "")
          val body = testTextByName[cls]
          if (body == null || (mtd.isNotEmpty() && !body.contains(mtd))) {
            missingContractTests.add("$id ($contractTest)")
          }
        }
      }
    }

    val errors = mutableListOf<String>()
    if (todoRows.isNotEmpty()) errors.add("TODO rows in COMPLIANCE_LEDGER.md: ${todoRows.joinToString(", ")}")
    if (missingTests.isNotEmpty()) errors.add("Missing tests for DONE rows: ${missingTests.joinToString(", ")}")
    if (missingExcludedReasons.isNotEmpty()) errors.add("EXCLUDED rows missing from DECISIONS.md: ${missingExcludedReasons.joinToString(", ")}")
    if (ignoredTests.isNotEmpty()) errors.add("@Ignore found in test files: ${ignoredTests.joinToString(", ")}")
    if (missingFromCatalog.isNotEmpty()) errors.add("Tools in tool_parity.json missing from registry: ${missingFromCatalog.joinToString(", ")}")
    if (missingContractTests.isNotEmpty()) errors.add("Missing contract tests in tool_parity.json: ${missingContractTests.joinToString(", ")}")

    if (errors.isNotEmpty()) {
      throw GradleException("verifyCompliance FAILED:\n- " + errors.joinToString("\n- "))
    }
    println("verifyCompliance PASSED: 0 TODOs, all ${entries.size} parity rows and tests verified.")
  }
}
