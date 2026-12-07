package com.fluxo

import java.nio.charset.CodingErrorAction

/**
 * Anexos — detecção do tipo real por magic bytes (item 12 da
 * auditoria). Antes, o `tipoMime` era copiado do `Content-Type`
 * enviado pelo cliente e refletido no download: um HTML (ou SVG com
 * script) enviado como `image/png` voltava com o MIME mentido, e um
 * download servido como `text/html` podia executar no contexto do
 * app. Agora o tipo é DERIVADO do conteúdo, e só tipos da allowlist
 * passam; o resto é recusado com 400 no upload e servido como
 * `application/octet-stream` no download (linhas antigas podem ter
 * MIME arbitrário gravado).
 *
 * Allowlist (magic bytes + extensão):
 * - PNG, JPEG, GIF, WebP, PDF — pelos bytes, extensão só conferida
 *   por coerência (o tipo vem dos bytes, não da extensão).
 * - ZIP (`PK\x03\x04`, `PK\x05\x06` ou `PK\x07\x08`) — SÓ com extensão
 *   de arquivo zip ou de escritório (.zip, .docx, .xlsx, .pptx, .odt,
 *   .ods, .odp). Um ZIP com extensão .html, por exemplo, é recusado.
 * - Texto simples (.txt, .md, .csv, .json) — só quando o conteúdo é
 *   UTF-8 válido (decodificação estrita, sem substituição).
 *
 * Fora disso (HTML, SVG, JS, executáveis, Office antigo .doc/.xls
 * com magic OLE, ...): null — recusado no upload.
 */
object Anexos {
    /** MIME permitidos no download (o resto vira octet-stream). */
    val MIME_PERMITIDOS = setOf(
        "image/png", "image/jpeg", "image/gif", "image/webp",
        "application/pdf",
        "application/zip",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/vnd.oasis.opendocument.text",
        "application/vnd.oasis.opendocument.spreadsheet",
        "application/vnd.oasis.opendocument.presentation",
        "text/plain", "text/markdown", "text/csv", "application/json"
    )

    private val EXTENSOES_ZIP = mapOf(
        "zip" to "application/zip",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation"
    )

    private val EXTENSOES_TEXTO = mapOf(
        "txt" to "text/plain",
        "md" to "text/markdown",
        "csv" to "text/csv",
        "json" to "application/json"
    )

    /** Extensão do nome (minúscula, sem o ponto), ou null sem extensão. */
    fun extensao(nome: String): String? {
        val base = nome.substringAfterLast('/', nome).substringAfterLast('\\', nome)
        val ponto = base.lastIndexOf('.')
        if (ponto <= 0 || ponto == base.length - 1) return null
        return base.substring(ponto + 1).lowercase()
    }

    private fun comecaCom(conteudo: ByteArray, prefixo: ByteArray): Boolean {
        if (conteudo.size < prefixo.size) return false
        for (i in prefixo.indices) if (conteudo[i] != prefixo[i]) return false
        return true
    }

    private fun ehUtf8Valido(conteudo: ByteArray): Boolean = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(conteudo))
        // Conteúdo com byte NUL não é texto legível (binário disfarçado).
        !conteudo.contains(0)
    } catch (_: Exception) {
        false
    }

    /**
     * Tipo real do conteúdo, ou null quando não está na allowlist.
     * A decisão é pelos BYTES; a extensão só desambigua ZIP e texto.
     */
    fun detectarTipo(conteudo: ByteArray, nome: String): String? {
        // Arquivo vazio não carrega nenhum sinal de tipo.
        if (conteudo.isEmpty()) return null
        val ext = extensao(nome)
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (comecaCom(conteudo, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))) {
            return "image/png"
        }
        // JPEG: FF D8 FF
        if (comecaCom(conteudo, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))) {
            return "image/jpeg"
        }
        // GIF: GIF87a / GIF89a
        if (comecaCom(conteudo, "GIF87a".toByteArray(Charsets.US_ASCII)) ||
            comecaCom(conteudo, "GIF89a".toByteArray(Charsets.US_ASCII))
        ) {
            return "image/gif"
        }
        // WebP: RIFF....WEBP
        if (conteudo.size >= 12 && comecaCom(conteudo, "RIFF".toByteArray(Charsets.US_ASCII)) &&
            comecaCom(conteudo.copyOfRange(8, 12), "WEBP".toByteArray(Charsets.US_ASCII))
        ) {
            return "image/webp"
        }
        // PDF: %PDF-
        if (comecaCom(conteudo, "%PDF-".toByteArray(Charsets.US_ASCII))) {
            return "application/pdf"
        }
        // ZIP: PK\x03\x04 (comum), PK\x05\x06 (vazio) ou PK\x07\x08
        // — só com extensão de zip/escritório permitida.
        val ehZip = comecaCom(conteudo, byteArrayOf(0x50, 0x4B, 0x03, 0x04)) ||
            comecaCom(conteudo, byteArrayOf(0x50, 0x4B, 0x05, 0x06)) ||
            comecaCom(conteudo, byteArrayOf(0x50, 0x4B, 0x07, 0x08))
        if (ehZip) return EXTENSOES_ZIP[ext]
        // Texto: extensão conhecida + UTF-8 válido.
        val mimeTexto = EXTENSOES_TEXTO[ext]
        if (mimeTexto != null && ehUtf8Valido(conteudo)) return mimeTexto
        return null
    }

    /**
     * MIME seguro para servir no download: o gravado, quando está na
     * allowlist; `application/octet-stream` para qualquer outro valor
     * (linhas antigas com MIME arbitrário do cliente).
     */
    fun mimeParaDownload(tipoMimeGravado: String): String =
        if (tipoMimeGravado in MIME_PERMITIDOS) tipoMimeGravado
        else "application/octet-stream"

    /**
     * Tipos seguros para abrir no visualizador do navegador (`inline`):
     * imagens raster e PDF — todos da allowlist, sem script possível.
     * Não há `text/html` nem SVG na allowlist (o upload os recusa),
     * então nada servido como `inline` executa no contexto do app; o
     * `nosniff` global impede o navegador de reinterpretar o MIME.
     * Texto, ZIP e escritório continuam `attachment` (download).
     */
    val MIME_INLINE = setOf(
        "image/png", "image/jpeg", "image/gif", "image/webp",
        "application/pdf"
    )

    /** `inline` para os tipos visualizáveis, `attachment` para o resto. */
    fun disposicao(tipoMimeGravado: String): String =
        if (mimeParaDownload(tipoMimeGravado) in MIME_INLINE) "inline" else "attachment"
}
