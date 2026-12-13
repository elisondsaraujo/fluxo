package com.fluxo

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.*
import kotlinx.serialization.SerializationException

private const val COR_PADRAO = "#0079bf"

/** Janela do rate limit de escrita (15 min). */
private const val JANELA_ESCRITA_MS = 15L * 60 * 1000

/**
 * Rate limit das rotas de escrita (criar/editar/apagar/mover/
 * duplicar/anexar/comentar): 300 req/15min por usuário + 200/IP/
 * 15min. Responde 429 quando estoura. GETs de leitura NÃO são
 * limitados. Os contadores vivem no banco ([LimitadorRate],
 * migração v7) — valem entre instâncias e sobrevivem a restarts.
 */
private suspend fun ApplicationCall.limitarEscrita(usuarioId: Long, limitador: LimitadorRate): Boolean {
    val ip = ipCliente()
    if (!limitador.tentar("escrita:usuario:$usuarioId", 300, JANELA_ESCRITA_MS) ||
        !limitador.tentar("escrita:ip:$ip", 200, JANELA_ESCRITA_MS)
    ) {
        respond(
            HttpStatusCode.TooManyRequests,
            ErroResposta("Muitas alterações. Aguarde 15 minutos.")
        )
        return false
    }
    return true
}

/** Header com o total da listagem (a resposta continua sendo o array — o frontend não muda). */
private const val HEADER_TOTAL = "X-Total-Count"

/**
 * Lê `?limit=` e `?offset=` da query: padrão 100/0, teto 200.
 * Retorna null quando inválido (a rota responde 400): texto
 * não-numérico, limit menor que 1 ou offset negativo. Limit acima
 * do teto é cortado para o teto, não é erro.
 */
private fun ApplicationCall.paginacao(): Pair<Int, Int>? {
    val limitParam = request.queryParameters["limit"]
    val offsetParam = request.queryParameters["offset"]
    val limit = if (limitParam == null) Validacao.LIMITE_PADRAO_LISTA
        else limitParam.toIntOrNull() ?: return null
    val offset = if (offsetParam == null) 0
        else offsetParam.toIntOrNull() ?: return null
    if (limit < 1 || offset < 0) return null
    return minOf(limit, Validacao.LIMITE_MAX_LISTA) to offset
}

/** 400 com mensagem — o frontend mostra o texto no toast. */
private suspend fun ApplicationCall.erro400(mensagem: String) =
    respond(HttpStatusCode.BadRequest, ErroResposta(mensagem))

private suspend fun ApplicationCall.erro404(mensagem: String) =
    respond(HttpStatusCode.NotFound, ErroResposta(mensagem))

/**
 * Lê o canal em blocos de 8 KiB, devolvendo null quando o total
 * passa do limite — o upload é abortado com 413 sem carregar um
 * arquivo gigante inteiro na memória. O `forEachPart` do Ktor é
 * suspend, então a leitura por `ByteReadChannel` funciona aqui.
 */
private suspend fun lerComLimite(canal: io.ktor.utils.io.ByteReadChannel, limite: Long): ByteArray? {
    val saida = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0L
    while (!canal.isClosedForRead) {
        val lidos = canal.readAvailable(buffer)
        if (lidos < 0) break
        total += lidos
        if (total > limite) return null
        saida.write(buffer, 0, lidos)
    }
    return saida.toByteArray()
}

fun Application.rotasFluxo(repo: Repositorio, banco: Banco, repoAuth: RepositorioAuth, limitador: LimitadorRate) {
    routing {
        get("/health") {
            if (banco.ping()) {
                call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
            } else {
                call.respond(HttpStatusCode.ServiceUnavailable, ErroResposta("banco indisponível"))
            }
        }

        route("/api") {
            // ------------------------- Quadros -------------------------
            get("/quadros") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val (limit, offset) = call.paginacao()
                    ?: return@get call.erro400("limit e offset devem ser inteiros (limit de 1 a 200, offset a partir de 0)")
                call.response.header(HEADER_TOTAL, repo.contarQuadrosPorArquivado(false, usuarioId).toString())
                call.respond(repo.listarQuadrosPara(usuarioId, limit, offset))
            }

            // Literal antes de "/quadros/{id}": senão "arquivados"
            // cairia no parâmetro e viraria 400.
            get("/quadros/arquivados") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val (limit, offset) = call.paginacao()
                    ?: return@get call.erro400("limit e offset devem ser inteiros (limit de 1 a 200, offset a partir de 0)")
                call.response.header(HEADER_TOTAL, repo.contarQuadrosPorArquivado(true, usuarioId).toString())
                call.respond(repo.listarArquivadosPara(usuarioId, limit, offset))
            }

            post("/quadros") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val corpo = try {
                    call.receive<CriarQuadroRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val nome = Validacao.textoValido(corpo.nome, Validacao.MAX_NOME_QUADRO)
                    ?: return@post call.erro400("nome do quadro é obrigatório (até ${Validacao.MAX_NOME_QUADRO} caracteres)")
                val cor = corpo.cor?.let {
                    if (!Validacao.corValida(it)) return@post call.erro400("cor inválida (use #RRGGBB)")
                    it.lowercase()
                } ?: COR_PADRAO
                if (Modelos.colunasDo(corpo.modelo) == null) {
                    return@post call.erro400("modelo desconhecido: use 'branco' ou 'consultorio'")
                }
                call.respond(HttpStatusCode.Created, repo.criarQuadroPara(usuarioId, nome, corpo.modelo, cor))
            }

            get("/quadros/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadro = repo.buscarQuadroPara(id, usuarioId)
                    ?: return@get call.erro404("quadro não encontrado")
                call.respond(quadro)
            }

            // Cartões arquivados do quadro (Fase 1, migração v8): fora
            // do quadro, com restauração pelo estado do cartão.
            get("/quadros/{id}/cartoes-arquivados") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val lista = repo.listarCartoesArquivados(id, usuarioId)
                    ?: return@get call.erro404("quadro não encontrado")
                call.respond(lista)
            }

            put("/quadros/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<RenomearQuadroRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                val nome = corpo.nome?.let {
                    Validacao.textoValido(it, Validacao.MAX_NOME_QUADRO)
                        ?: return@put call.erro400("nome inválido (até ${Validacao.MAX_NOME_QUADRO} caracteres)")
                }
                val cor = corpo.cor?.let {
                    if (!Validacao.corValida(it)) return@put call.erro400("cor inválida (use #RRGGBB)")
                    it.lowercase()
                }
                if (nome == null && cor == null && corpo.arquivado == null) {
                    return@put call.erro400("nada para alterar")
                }
                // 404 também quando o quadro é de outro usuário: o
                // recurso "não existe" para quem não é dono.
                if (!repo.quadroPertenceA(id, usuarioId)) {
                    return@put call.erro404("quadro não encontrado")
                }
                if (!repo.renomearQuadro(id, nome, cor, corpo.arquivado, usuarioId)) {
                    return@put call.erro404("quadro não encontrado")
                }
                call.respond(repo.buscarQuadro(id)!!)
            }

            post("/quadros/{id}/duplicar") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val copia = repo.duplicarQuadroPara(id, usuarioId)
                    ?: return@post call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.Created, copia)
            }

            delete("/quadros/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                if (!repo.quadroPertenceA(id, usuarioId)) {
                    return@delete call.erro404("quadro não encontrado")
                }
                if (!repo.excluirQuadro(id, usuarioId)) return@delete call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Colunas -------------------------
            post("/quadros/{id}/colunas") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val quadroId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val corpo = try {
                    call.receive<CriarColunaRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val nome = Validacao.textoValido(corpo.nome, Validacao.MAX_NOME_COLUNA)
                    ?: return@post call.erro400("nome da coluna é obrigatório (até ${Validacao.MAX_NOME_COLUNA} caracteres)")
                if (!repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@post call.erro404("quadro não encontrado")
                }
                val coluna = repo.criarColuna(quadroId, nome, usuarioId)
                    ?: return@post call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.Created, coluna)
            }

            put("/colunas/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<EditarColunaRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                val nome = corpo.nome?.let {
                    Validacao.textoValido(it, Validacao.MAX_NOME_COLUNA)
                        ?: return@put call.erro400("nome inválido (até ${Validacao.MAX_NOME_COLUNA} caracteres)")
                }
                if (corpo.posicao != null && corpo.posicao < 0) {
                    return@put call.erro400("posição inválida")
                }
                if (nome == null && corpo.posicao == null) return@put call.erro400("nada para alterar")
                val quadroId = repo.quadroIdDaColuna(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("coluna não encontrada")
                }
                if (!repo.editarColuna(id, nome, corpo.posicao, usuarioId)) return@put call.erro404("coluna não encontrada")
                call.respond(repo.buscarColuna(id)!!)
            }

            delete("/colunas/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                val quadroId = repo.quadroIdDaColuna(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@delete call.erro404("coluna não encontrada")
                }
                if (!repo.excluirColuna(id, usuarioId)) return@delete call.erro404("coluna não encontrada")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Cartões -------------------------
            post("/colunas/{id}/cartoes") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val colunaId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val corpo = try {
                    call.receive<CriarCartaoRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val titulo = Validacao.textoValido(corpo.titulo, Validacao.MAX_TITULO_CARTAO)
                    ?: return@post call.erro400("título do cartão é obrigatório (até ${Validacao.MAX_TITULO_CARTAO} caracteres)")
                val descricao = corpo.descricao.trim().take(Validacao.MAX_DESCRICAO)
                if (!Validacao.prioridadeValida(corpo.prioridade)) {
                    return@post call.erro400("prioridade inválida: use 'baixa', 'media' ou 'alta'")
                }
                if (!Validacao.dataLimiteValida(corpo.dataLimite)) {
                    return@post call.erro400("data limite inválida (use AAAA-MM-DD)")
                }
                val quadroId = repo.quadroIdDaColuna(colunaId)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@post call.erro404("coluna não encontrada")
                }
                val cartao = repo.criarCartao(colunaId, titulo, descricao, corpo.prioridade, corpo.dataLimite, usuarioId)
                    ?: return@post call.erro404("coluna não encontrada")
                call.respond(HttpStatusCode.Created, cartao)
            }

            get("/cartoes/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@get call.erro404("cartão não encontrado")
                }
                val cartao = repo.buscarCartaoDetalhe(id) ?: return@get call.erro404("cartão não encontrado")
                call.respond(cartao)
            }

            put("/cartoes/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<EditarCartaoRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                val titulo = corpo.titulo?.let {
                    Validacao.textoValido(it, Validacao.MAX_TITULO_CARTAO)
                        ?: return@put call.erro400("título inválido (até ${Validacao.MAX_TITULO_CARTAO} caracteres)")
                }
                val descricao = corpo.descricao?.let { it.trim().take(Validacao.MAX_DESCRICAO) }
                val prioridade = corpo.prioridade?.let {
                    if (!Validacao.prioridadeValida(it)) {
                        return@put call.erro400("prioridade inválida: use 'baixa', 'media' ou 'alta'")
                    }
                    it
                }
                if (corpo.dataLimite != null && !Validacao.dataLimiteValida(corpo.dataLimite)) {
                    return@put call.erro400("data limite inválida (use AAAA-MM-DD)")
                }
                if (titulo == null && descricao == null && prioridade == null &&
                    corpo.dataLimite == null && !corpo.removerDataLimite
                ) {
                    return@put call.erro400("nada para alterar")
                }
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("cartão não encontrado")
                }
                if (!repo.editarCartao(id, titulo, descricao, prioridade, corpo.dataLimite, corpo.removerDataLimite, usuarioId)) {
                    return@put call.erro404("cartão não encontrado")
                }
                call.respond(repo.buscarCartao(id)!!)
            }

            delete("/cartoes/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@delete call.erro404("cartão não encontrado")
                }
                if (!repo.excluirCartao(id, usuarioId)) return@delete call.erro404("cartão não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }

            put("/cartoes/{id}/mover") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<MoverCartaoRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                if (corpo.posicao < 0) return@put call.erro400("posição inválida")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("cartão ou coluna não encontrado")
                }
                // A coluna de destino também precisa ser do usuário
                // (o cartão pode trocar de quadro, desde que os dois
                // quadros sejam do mesmo dono).
                val quadroDestinoId = repo.quadroIdDaColuna(corpo.colunaId)
                if (quadroDestinoId == null || !repo.quadroPertenceA(quadroDestinoId, usuarioId)) {
                    return@put call.erro404("cartão ou coluna não encontrado")
                }
                val cartao = repo.moverCartao(id, corpo.colunaId, corpo.posicao, usuarioId)
                    ?: return@put call.erro404("cartão ou coluna não encontrado")
                call.respond(cartao)
            }

            // Estado do cartão (Fase 1, migração v8; referência Kan
            // Do): sinalizar, concluir e arquivar. Só os campos
            // presentes no corpo mudam.
            put("/cartoes/{id}/estado") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<EstadoCartaoRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                if (corpo.sinalizado == null && corpo.concluido == null && corpo.arquivado == null) {
                    return@put call.erro400("nada para alterar")
                }
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("cartão não encontrado")
                }
                if (!repo.atualizarEstadoCartao(id, corpo.sinalizado, corpo.concluido, corpo.arquivado, usuarioId)) {
                    return@put call.erro404("cartão não encontrado")
                }
                call.respond(repo.buscarCartao(id)!!)
            }

            // ------------------------- Subtarefas -------------------------
            get("/cartoes/{id}/subtarefas") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@get call.erro404("cartão não encontrado")
                }
                val (limit, offset) = call.paginacao()
                    ?: return@get call.erro400("limit e offset devem ser inteiros (limit de 1 a 200, offset a partir de 0)")
                val lista = repo.listarSubtarefas(id, limit, offset) ?: return@get call.erro404("cartão não encontrado")
                call.response.header(HEADER_TOTAL, repo.contarSubtarefas(id).toString())
                call.respond(lista)
            }

            post("/cartoes/{id}/subtarefas") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val cartaoId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val corpo = try {
                    call.receive<CriarSubtarefaRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val titulo = Validacao.textoValido(corpo.titulo, Validacao.MAX_TITULO_SUBTAREFA)
                    ?: return@post call.erro400("título da subtarefa é obrigatório (até ${Validacao.MAX_TITULO_SUBTAREFA} caracteres)")
                val quadroId = repo.quadroIdDoCartao(cartaoId)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@post call.erro404("cartão não encontrado")
                }
                val subtarefa = repo.criarSubtarefa(cartaoId, titulo, usuarioId)
                    ?: return@post call.erro404("cartão não encontrado")
                call.respond(HttpStatusCode.Created, subtarefa)
            }

            put("/subtarefas/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<EditarSubtarefaRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                val titulo = corpo.titulo?.let {
                    Validacao.textoValido(it, Validacao.MAX_TITULO_SUBTAREFA)
                        ?: return@put call.erro400("título inválido (até ${Validacao.MAX_TITULO_SUBTAREFA} caracteres)")
                }
                if (corpo.posicao != null && corpo.posicao < 0) {
                    return@put call.erro400("posição inválida")
                }
                if (titulo == null && corpo.concluida == null && corpo.posicao == null) {
                    return@put call.erro400("nada para alterar")
                }
                val quadroId = repo.quadroIdDaSubtarefa(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("subtarefa não encontrada")
                }
                if (!repo.editarSubtarefa(id, titulo, corpo.concluida, corpo.posicao, usuarioId)) {
                    return@put call.erro404("subtarefa não encontrada")
                }
                call.respond(HttpStatusCode.NoContent)
            }

            put("/subtarefas/{id}/alternar") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@put
                if (!call.limitarEscrita(usuarioId, limitador)) return@put
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val quadroId = repo.quadroIdDaSubtarefa(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@put call.erro404("subtarefa não encontrada")
                }
                val subtarefa = repo.alternarSubtarefa(id, usuarioId)
                    ?: return@put call.erro404("subtarefa não encontrada")
                call.respond(subtarefa)
            }

            delete("/subtarefas/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                val quadroId = repo.quadroIdDaSubtarefa(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@delete call.erro404("subtarefa não encontrada")
                }
                if (!repo.excluirSubtarefa(id, usuarioId)) return@delete call.erro404("subtarefa não encontrada")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Comentários -------------------------
            get("/cartoes/{id}/comentarios") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@get call.erro404("cartão não encontrado")
                }
                val (limit, offset) = call.paginacao()
                    ?: return@get call.erro400("limit e offset devem ser inteiros (limit de 1 a 200, offset a partir de 0)")
                val lista = repo.listarComentarios(id, limit, offset) ?: return@get call.erro404("cartão não encontrado")
                call.response.header(HEADER_TOTAL, repo.contarComentarios(id).toString())
                call.respond(lista)
            }

            post("/cartoes/{id}/comentarios") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val cartaoId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val corpo = try {
                    call.receive<CriarComentarioRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val texto = Validacao.textoValido(corpo.texto, Validacao.MAX_COMENTARIO)
                    ?: return@post call.erro400("comentário é obrigatório (até ${Validacao.MAX_COMENTARIO} caracteres)")
                val quadroId = repo.quadroIdDoCartao(cartaoId)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@post call.erro404("cartão não encontrado")
                }
                val comentario = repo.criarComentario(cartaoId, texto, usuarioId)
                    ?: return@post call.erro404("cartão não encontrado")
                call.respond(HttpStatusCode.Created, comentario)
            }

            delete("/comentarios/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                val quadroId = repo.quadroIdDoComentario(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@delete call.erro404("comentário não encontrado")
                }
                if (!repo.excluirComentario(id, usuarioId)) return@delete call.erro404("comentário não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Anexos -------------------------
            get("/cartoes/{id}/anexos") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@get call.erro404("cartão não encontrado")
                }
                val (limit, offset) = call.paginacao()
                    ?: return@get call.erro400("limit e offset devem ser inteiros (limit de 1 a 200, offset a partir de 0)")
                val lista = repo.listarAnexos(id, limit, offset) ?: return@get call.erro404("cartão não encontrado")
                call.response.header(HEADER_TOTAL, repo.contarAnexos(id).toString())
                call.respond(lista)
            }

            post("/cartoes/{id}/anexos") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@post
                if (!call.limitarEscrita(usuarioId, limitador)) return@post
                val cartaoId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val quadroId = repo.quadroIdDoCartao(cartaoId)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@post call.erro404("cartão não encontrado")
                }
                if (repo.buscarCartao(cartaoId) == null) {
                    return@post call.erro404("cartão não encontrado")
                }
                val multipart = try {
                    call.receiveMultipart()
                } catch (_: Exception) {
                    return@post call.erro400("envio inválido (use multipart com o campo 'arquivo')")
                }
                var nome: String? = null
                var conteudo: ByteArray? = null
                var grandeDemais = false
                var totalDemais = false
                // Teto do corpo multipart TOTAL (6 MiB): soma o arquivo
                // (já limitado a 5 MiB em streaming) e as demais partes
                // (campos de formulário). Partes de arquivo extras com
                // o mesmo nome são descartadas sem leitura — os bytes
                // delas nunca chegam à memória.
                var totalLido = 0L
                multipart.forEachPart { parte ->
                    when (parte) {
                        is PartData.FileItem -> {
                            if (parte.name == "arquivo" && conteudo == null && !grandeDemais) {
                                nome = parte.originalFileName?.trim()?.takeIf { it.isNotEmpty() }
                                conteudo = lerComLimite(parte.provider(), Validacao.MAX_ANEXO_BYTES)
                                val lido = conteudo
                                if (lido == null) {
                                    grandeDemais = true
                                } else {
                                    totalLido += lido.size
                                    if (totalLido > Validacao.MAX_MULTIPART_TOTAL_BYTES) totalDemais = true
                                }
                            }
                            parte.release()
                        }
                        is PartData.FormItem -> {
                            totalLido += parte.value.length
                            if (totalLido > Validacao.MAX_MULTIPART_TOTAL_BYTES) totalDemais = true
                            parte.release()
                        }
                        else -> parte.release()
                    }
                }
                if (grandeDemais) {
                    return@post call.respond(
                        HttpStatusCode.PayloadTooLarge,
                        ErroResposta("arquivo maior que 5 MiB")
                    )
                }
                if (totalDemais) {
                    return@post call.respond(
                        HttpStatusCode.PayloadTooLarge,
                        ErroResposta("envio maior que 6 MiB")
                    )
                }
                // O `var` é mutado dentro do forEachPart, então o smart
                // cast não vale: o Elvis aqui garante o tipo não-nulo.
                val nomeArquivo = nome ?: return@post call.erro400("nenhum arquivo enviado (campo 'arquivo')")
                if (nomeArquivo.length > Validacao.MAX_NOME_ARQUIVO) {
                    return@post call.erro400("nome do arquivo maior que ${Validacao.MAX_NOME_ARQUIVO} caracteres")
                }
                val conteudoArquivo = conteudo ?: return@post call.erro400("nenhum arquivo enviado (campo 'arquivo')")
                // O tipo vem dos MAGIC BYTES do conteúdo (ver Anexos),
                // nunca do Content-Type enviado pelo cliente: um HTML
                // disfarçado de image/png é recusado com 400.
                val tipoMime = Anexos.detectarTipo(conteudoArquivo, nomeArquivo)
                    ?: return@post call.erro400("tipo de arquivo não permitido")
                val anexo = try {
                    repo.criarAnexo(cartaoId, nomeArquivo, tipoMime, conteudoArquivo, usuarioId)
                } catch (e: IllegalStateException) {
                    return@post call.erro400(e.message ?: "limite de anexos atingido")
                } ?: return@post call.erro404("cartão não encontrado")
                call.respond(HttpStatusCode.Created, anexo)
            }

            get("/anexos/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@get
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadroId = repo.quadroIdDoAnexo(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@get call.erro404("anexo não encontrado")
                }
                val anexo = repo.buscarAnexo(id) ?: return@get call.erro404("anexo não encontrado")
                val nomeSeguro = anexo.nome
                    .replace("\\", "_").replace("\"", "_")
                    .replace("\r", "").replace("\n", "")
                    .take(Validacao.MAX_NOME_ARQUIVO)
                // A disposição é `inline` só para imagens e PDF
                // (visualizáveis, sem script — ver Anexos.MIME_INLINE):
                // o navegador abre no visualizador; o resto baixa com
                // `attachment`.
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "${Anexos.disposicao(anexo.tipoMime)}; filename=\"$nomeSeguro\""
                )
                // Só MIME da allowlist sai no download: linhas antigas
                // (com o MIME copiado do cliente) e qualquer valor fora
                // da allowlist viram application/octet-stream — um HTML
                // gravado nunca é servido como text/html.
                val tipo = runCatching { ContentType.parse(Anexos.mimeParaDownload(anexo.tipoMime)) }
                    .getOrDefault(ContentType.Application.OctetStream)
                call.respondBytes(anexo.conteudo, tipo)
            }

            delete("/anexos/{id}") {
                val usuarioId = call.exigirAuth(repoAuth) ?: return@delete
                if (!call.limitarEscrita(usuarioId, limitador)) return@delete
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                val quadroId = repo.quadroIdDoAnexo(id)
                if (quadroId == null || !repo.quadroPertenceA(quadroId, usuarioId)) {
                    return@delete call.erro404("anexo não encontrado")
                }
                if (!repo.excluirAnexo(id, usuarioId)) return@delete call.erro404("anexo não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
