package com.fluxo

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException

private const val COR_PADRAO = "#0079bf"

/** 400 com mensagem — o frontend mostra o texto no toast. */
private suspend fun ApplicationCall.erro400(mensagem: String) =
    respond(HttpStatusCode.BadRequest, ErroResposta(mensagem))

private suspend fun ApplicationCall.erro404(mensagem: String) =
    respond(HttpStatusCode.NotFound, ErroResposta(mensagem))

fun Application.rotasFluxo(repo: Repositorio, banco: Banco) {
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
                call.respond(repo.listarQuadros())
            }

            // Literal antes de "/quadros/{id}": senão "arquivados"
            // cairia no parâmetro e viraria 400.
            get("/quadros/arquivados") {
                call.respond(repo.listarArquivados())
            }

            post("/quadros") {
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
                call.respond(HttpStatusCode.Created, repo.criarQuadro(nome, corpo.modelo, cor))
            }

            get("/quadros/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val quadro = repo.buscarQuadro(id) ?: return@get call.erro404("quadro não encontrado")
                call.respond(quadro)
            }

            put("/quadros/{id}") {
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
                if (!repo.renomearQuadro(id, nome, cor, corpo.arquivado)) {
                    return@put call.erro404("quadro não encontrado")
                }
                call.respond(repo.buscarQuadro(id)!!)
            }

            post("/quadros/{id}/duplicar") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val copia = repo.duplicarQuadro(id)
                    ?: return@post call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.Created, copia)
            }

            delete("/quadros/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                if (!repo.excluirQuadro(id)) return@delete call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Colunas -------------------------
            post("/quadros/{id}/colunas") {
                val quadroId = call.parameters["id"]?.toLongOrNull()
                    ?: return@post call.erro400("id inválido")
                val corpo = try {
                    call.receive<CriarColunaRequest>()
                } catch (_: SerializationException) {
                    return@post call.erro400("corpo inválido")
                }
                val nome = Validacao.textoValido(corpo.nome, Validacao.MAX_NOME_COLUNA)
                    ?: return@post call.erro400("nome da coluna é obrigatório (até ${Validacao.MAX_NOME_COLUNA} caracteres)")
                val coluna = repo.criarColuna(quadroId, nome)
                    ?: return@post call.erro404("quadro não encontrado")
                call.respond(HttpStatusCode.Created, coluna)
            }

            put("/colunas/{id}") {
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
                if (!repo.editarColuna(id, nome, corpo.posicao)) return@put call.erro404("coluna não encontrada")
                call.respond(repo.buscarColuna(id)!!)
            }

            delete("/colunas/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                if (!repo.excluirColuna(id)) return@delete call.erro404("coluna não encontrada")
                call.respond(HttpStatusCode.NoContent)
            }

            // ------------------------- Cartões -------------------------
            post("/colunas/{id}/cartoes") {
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
                val cartao = repo.criarCartao(colunaId, titulo, descricao, corpo.prioridade, corpo.dataLimite)
                    ?: return@post call.erro404("coluna não encontrada")
                call.respond(HttpStatusCode.Created, cartao)
            }

            get("/cartoes/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@get call.erro400("id inválido")
                val cartao = repo.buscarCartao(id) ?: return@get call.erro404("cartão não encontrado")
                call.respond(cartao)
            }

            put("/cartoes/{id}") {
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
                if (!repo.editarCartao(id, titulo, descricao, prioridade, corpo.dataLimite, corpo.removerDataLimite)) {
                    return@put call.erro404("cartão não encontrado")
                }
                call.respond(repo.buscarCartao(id)!!)
            }

            delete("/cartoes/{id}") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@delete call.erro400("id inválido")
                if (!repo.excluirCartao(id)) return@delete call.erro404("cartão não encontrado")
                call.respond(HttpStatusCode.NoContent)
            }

            put("/cartoes/{id}/mover") {
                val id = call.parameters["id"]?.toLongOrNull()
                    ?: return@put call.erro400("id inválido")
                val corpo = try {
                    call.receive<MoverCartaoRequest>()
                } catch (_: SerializationException) {
                    return@put call.erro400("corpo inválido")
                }
                if (corpo.posicao < 0) return@put call.erro400("posição inválida")
                val cartao = repo.moverCartao(id, corpo.colunaId, corpo.posicao)
                    ?: return@put call.erro404("cartão ou coluna não encontrado")
                call.respond(cartao)
            }
        }
    }
}
