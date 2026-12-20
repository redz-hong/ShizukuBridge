package com.hongzhong.shizukubridge

/**
 * 针对 /api/shizuku/exec 的命令注入防护。
 */
object SecurityGuard {
    const val MAX_COMMAND_LENGTH = 4096

    data class ValidationResult(
        val allowed: Boolean,
        val httpStatus: Int = 200,
        val error: String? = null
    )

    // 危险命令黑名单正则：统一忽略大小写匹配
    private val DANGEROUS_PATTERNS: List<Regex> = listOf(
        Regex("""\brm\s+-rf\b""", RegexOption.IGNORE_CASE),
        Regex("""\brm\s+-r\s+-f\b""", RegexOption.IGNORE_CASE),
        Regex("""\bmkfs(\.[a-zA-Z0-9]+)?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdd\s+if=""", RegexOption.IGNORE_CASE),
        Regex(""">\s*/dev/""", RegexOption.IGNORE_CASE),
        Regex("""\breboot\b""", RegexOption.IGNORE_CASE),
        Regex("""\bshutdown\b""", RegexOption.IGNORE_CASE),
        Regex("""\bpm\s+uninstall\b""", RegexOption.IGNORE_CASE),
        Regex("""\bsettings\s+put\s+global\b""", RegexOption.IGNORE_CASE),
        Regex("""\bam\s+force-stop\s+com\.android\.""", RegexOption.IGNORE_CASE)
    )

    fun validateCommand(command: String): ValidationResult {
        if (command.isBlank()) {
            return ValidationResult(false, 400, "empty_command")
        }
        if (command.length > MAX_COMMAND_LENGTH) {
            return ValidationResult(false, 400, "command_too_long")
        }
        for (pattern in DANGEROUS_PATTERNS) {
            if (pattern.containsMatchIn(command)) {
                return ValidationResult(false, 403, "dangerous_command")
            }
        }
        return ValidationResult(true)
    }
}
