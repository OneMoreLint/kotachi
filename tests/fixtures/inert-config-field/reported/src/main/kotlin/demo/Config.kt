package demo

import org.springframework.boot.context.properties.ConfigurationProperties

data class ServerConfig(
    val host: String,
    val port: Int,
    // Reported: loaded, never read.
    val timeoutSeconds: Int = 30,
    // Reported: only a test reads it.
    val retries: Int = 3,
) {
    // Not reported: derived from the others.
    val address: String get() = "$host:$port"
}

fun loadConfig(): ServerConfig = ServerConfig(host = "localhost", port = 8080, timeoutSeconds = 10)

@ConfigurationProperties(prefix = "mail")
class MailProperties {
    var sender: String = "noreply@example.com"

    // Reported: Spring binds it, nothing reads it.
    var signature: String = ""
}
