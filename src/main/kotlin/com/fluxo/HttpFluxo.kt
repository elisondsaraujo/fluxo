package com.fluxo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Cliente HTTP mínimo (HttpURLConnection, sem libs novas) — usado pelo
 * envio de e-mail (Resend) e pelo login com Google. Mesmo desenho do
 * app irmão Vendi: timeouts de 15 s (conectar) / 30 s (ler), redirects
 * NÃO seguidos automaticamente, corpo lido por inteiro com o stream
 * sempre fechado, e teto de bytes para a resposta.
 */
data class RespostaHttp(
    val status: Int,
    val cabecalhos: Map<String, List<String>>,
    val corpo: ByteArray
)

/** A resposta passou do limite de bytes. */
class LimiteRespostaExcedido :
    RuntimeException("A resposta passa do limite de bytes.")

object ExecutorHttp {
    fun executar(
        metodo: String,
        url: String,
        token: String? = null,
        corpo: ByteArray? = null,
        contentType: String? = null,
        limiteBytes: Int? = null
    ): RespostaHttp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = metodo
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = false
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            if (corpo != null) {
                doOutput = true
                setRequestProperty("Content-Length", corpo.size.toString())
            }
        }
        if (corpo != null) conn.outputStream.use { it.write(corpo) }
        val status = conn.responseCode
        val cabecalhos = conn.headerFields.filterKeys { it != null }
        val tamanhoDeclarado = cabecalhos.entries
            .firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.firstOrNull()?.toLongOrNull()
        if (limiteBytes != null && tamanhoDeclarado != null && tamanhoDeclarado > limiteBytes) {
            throw LimiteRespostaExcedido()
        }
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val corpoResposta = if (stream == null) {
            ByteArray(0)
        } else if (limiteBytes == null) {
            stream.readBytes()
        } else {
            val saida = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val lidos = stream.read(buffer)
                if (lidos < 0) break
                total += lidos
                if (total > limiteBytes) throw LimiteRespostaExcedido()
                saida.write(buffer, 0, lidos)
            }
            saida.toByteArray()
        }
        return RespostaHttp(status, cabecalhos, corpoResposta)
    }
}

/** Codificação `application/x-www-form-urlencoded`. */
object FormUrl {
    fun encode(campos: Map<String, String>): String =
        campos.entries.joinToString("&") { (chave, valor) ->
            URLEncoder.encode(chave, Charsets.UTF_8) + "=" +
                URLEncoder.encode(valor, Charsets.UTF_8)
        }
}

/** Chamadas JSON sobre o executor único. */
object HttpJson {
    private val json = Json { ignoreUnknownKeys = true }

    private fun executarJson(
        metodo: String,
        url: String,
        token: String? = null,
        corpo: ByteArray? = null,
        contentType: String? = null
    ): JsonObject {
        val resposta = ExecutorHttp.executar(metodo, url, token, corpo, contentType, 1_048_576)
        val corpoTexto = String(resposta.corpo, Charsets.UTF_8)
        if (resposta.status !in 200..299) {
            // Só o status e a URL: o corpo da resposta de erro pode
            // carregar dados do usuário (ex.: o userinfo do Google).
            throw RuntimeException("HTTP ${resposta.status} em $url")
        }
        return json.parseToJsonElement(corpoTexto) as JsonObject
    }

    fun postForm(url: String, campos: Map<String, String>): JsonObject =
        executarJson(
            "POST",
            url,
            null,
            FormUrl.encode(campos).toByteArray(Charsets.UTF_8),
            "application/x-www-form-urlencoded"
        )

    fun postJson(url: String, token: String, corpoJson: String): JsonObject =
        executarJson(
            "POST",
            url,
            token,
            corpoJson.toByteArray(Charsets.UTF_8),
            "application/json"
        )

    fun getComBearer(url: String, token: String): JsonObject =
        executarJson("GET", url, token, null, null)
}
