package com.fluxo

import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.content.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

fun main() {
    // DATABASE_URL manda (Postgres, na Vercel); sem ela, SQLite local.
    val banco = Banco.criar()
    val repo = Repositorio(banco)
    val repoAuth = RepositorioAuth(banco)
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080

    // Fail-fast: o callback do Google precisa de uma base URL pública
    // para montar o redirect URI. Sem Google, APP_BASE_URL é opcional.
    val googleConfigurado = System.getenv("GOOGLE_CLIENT_ID")?.isNotBlank() == true &&
        System.getenv("GOOGLE_CLIENT_SECRET")?.isNotBlank() == true
    val baseUrl = System.getenv("APP_BASE_URL")?.trim()?.takeIf { it.isNotEmpty() }
    if (googleConfigurado && baseUrl == null) {
        System.err.println(
            "ERRO: GOOGLE_CLIENT_ID e GOOGLE_CLIENT_SECRET estão definidos, " +
                "mas APP_BASE_URL não. Defina APP_BASE_URL com a URL pública do app " +
                "(ex.: https://fluxo-elisonaraujos-projects.vercel.app) " +
                "ou remova as credenciais do Google."
        )
        kotlin.system.exitProcess(1)
    }
    if (!EnvioEmail.configurado()) {
        println("Aviso: RESEND_API_KEY não definida — o login por e-mail não envia código (veja o README).")
    } else if (EnvioEmail.usaRemetentePadrao()) {
        // Remetente padrão do Resend só entrega para o e-mail da
        // própria conta: sem este aviso, o cadastro de terceiros
        // falhava em silêncio e ninguém sabia o porquê no log.
        // O aviso não contém segredo (nem a chave, nem e-mails).
        println(EnvioEmail.avisoRemetentePadrao())
    }

    println("Fluxo — quadro Kanban")
    println("Banco: ${banco.descricao()} | porta: $port")

    // Timeouts do Netty (anti slowloris/conexão presa): leitura da
    // requisição e escrita da resposta com teto de 60 s — generoso
    // para upload/download de anexo de 5 MiB em rede móvel lenta, e
    // suficiente para não deixar conexão gotejando segurar a
    // instância. Os tetos de linha inicial (4 KiB) e de headers
    // (8 KiB) já são os padrões do Ktor/Netty e ficam como estão.
    embeddedServer(
        Netty,
        environment = applicationEnvironment {},
        configure = {
            connectors.add(
                EngineConnectorBuilder().apply {
                    host = "0.0.0.0"
                    this.port = port
                }
            )
            requestReadTimeoutSeconds = 60
            responseWriteTimeoutSeconds = 60
        }
    ) {
        configureApp(banco, repo, repoAuth)
    }.start(wait = true)
}

fun Application.configureApp(banco: Banco, repo: Repositorio, repoAuth: RepositorioAuth) {
    // Um limitador por app (não por rota): as duas funções de rota
    // compartilham os mesmos contadores no banco — e o expurgo
    // amortizado roda no máximo 1 vez por minuto por instância.
    val limitadorRate = LimitadorRate(banco)
    // Headers de segurança em TODAS as respostas (incluindo o
    // index.html estático, as rotas /api/*, os erros do StatusPages e
    // os redirects do OAuth): o interceptor roda na fase Call, antes
    // do roteamento. Ver CabecalhosSeguranca.kt para o conteúdo de
    // cada header e a justificativa da CSP. HSTS NÃO vai aqui: o edge
    // da Vercel já o injeta em produção (verificado por curl).
    intercept(ApplicationCallPipeline.Call) {
        cabecalhosSeguranca().forEach { (nome, valor) ->
            call.response.headers.append(nome, valor)
        }
        // Cache-Control por caminho (ver cacheControlPara): API e
        // /health nunca cacheiam; HTML/JS/CSS revalidam sempre
        // (nome sem hash — cache longo serviria versão velha após
        // deploy); ícones/manifest têm cache curto.
        cacheControlPara(call.request.path())?.let { valor ->
            call.response.headers.append(HttpHeaders.CacheControl, valor)
        }
        proceed()
    }
    // Guarda anti-flood + limite de corpo (proteção contra
    // DDoS/abuso na camada da aplicação — ver GuardaAntiFlood.kt):
    // roda ANTES do CSRF, do dispatcher IO e do roteamento, para
    // rejeitar abuso sem gastar banco, hash de senha ou leitura de
    // corpo. 429 com Retry-After ao estourar o teto por IP/minuto
    // (balde próprio, menor, para o /health); 413 quando o
    // Content-Length passa do teto da rota (JSON 64 KiB, upload
    // multipart 6 MiB + folga). Uso normal nunca encosta nos
    // limiares (ver a justificativa em GuardaAntiFlood.kt).
    val guardaAntiFlood = GuardaAntiFlood()
    intercept(ApplicationCallPipeline.Call) {
        val caminho = call.request.path()
        val decisao = if (caminho == "/health") {
            guardaAntiFlood.tentarSaude(call.ipCliente())
        } else {
            guardaAntiFlood.tentar(call.ipCliente())
        }
        if (!decisao.permitido) {
            call.response.headers.append(
                HttpHeaders.RetryAfter,
                decisao.retryAfterSegundos.toString()
            )
            call.respond(
                HttpStatusCode.TooManyRequests,
                ErroResposta("Muitas requisições. Aguarde um pouco e tente de novo.")
            )
            return@intercept
        }
        val metodo = call.request.httpMethod
        if (metodo == HttpMethod.Post || metodo == HttpMethod.Put ||
            metodo == HttpMethod.Patch || metodo == HttpMethod.Delete
        ) {
            val limite = limiteCorpoPara(caminho)
            val tamanho = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (limite != null && tamanho != null && tamanho > limite) {
                call.respond(
                    HttpStatusCode.PayloadTooLarge,
                    ErroResposta("corpo grande demais")
                )
                return@intercept
            }
        }
        proceed()
    }
    // CSRF (lote 3): nas escritas da API, a `Origin` — quando presente
    // — tem que ser a do próprio app (ver [origemPermitida]). Registrado
    // DEPOIS do interceptor de headers, para o 403 também carregar os
    // headers de segurança. Sem `proceed()` quando bloqueia: o 403 é a
    // resposta final da chamada. Leituras (GET) e rotas fora de /api
    // não passam por aqui.
    intercept(ApplicationCallPipeline.Call) {
        val metodo = call.request.httpMethod
        if ((metodo == HttpMethod.Post || metodo == HttpMethod.Put ||
                metodo == HttpMethod.Patch || metodo == HttpMethod.Delete) &&
            call.request.path().startsWith("/api")
        ) {
            val origem = call.request.headers[HttpHeaders.Origin]
            val host = call.request.headers[HttpHeaders.Host]
            if (!origemPermitida(origem, baseUrl(), host)) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    ErroResposta("Origem não permitida.")
                )
                return@intercept
            }
        }
        proceed()
    }
    // JDBC fora do event loop: TODAS as rotas /api/* (e o /health)
    // rodam no dispatcher IO. Os repositórios são síncronos (JDBC
    // bloqueante) e antes executavam nas threads de evento do Netty
    // — uma consulta lenta ao Neon atrasava todas as requisições.
    // Arquivos estáticos e páginas legais ficam fora (sem banco).
    intercept(ApplicationCallPipeline.Call) {
        val caminho = call.request.path()
        if (caminho == "/health" || caminho.startsWith("/api")) {
            emIO { proceed() }
        } else {
            proceed()
        }
    }
    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                prettyPrint = false
                // Sem isso, o kotlinx-serialization 1.11 omite campos com
                // valor padrão (ex.: `cartoes: []`) e o frontend quebra
                // ao ler `coluna.cartoes.length`.
                encodeDefaults = true
            }
        )
    }
    install(StatusPages) {
        exception<SerializationException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErroResposta("corpo inválido"))
        }
        exception<BancoIndisponivelException> { call, _ ->
            // Conexão caída no meio da operação: erro controlado,
            // sem detalhe interno; a próxima requisição reabre.
            System.err.println("ERRO: banco temporariamente indisponível")
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ErroResposta("Serviço temporariamente indisponível. Tente novamente em alguns instantes.")
            )
        }
        exception<Throwable> { call, causa ->
            // Só a classe da exceção vai para o log: a mensagem pode
            // carregar valores do banco (o Postgres inclui o valor em
            // unique violation — ex.: o e-mail do usuário) e vazar
            // dados pessoais no log do servidor.
            System.err.println("ERRO: ${causa::class.simpleName}")
            call.respond(HttpStatusCode.InternalServerError, ErroResposta("erro interno"))
        }
    }
    rotasFluxo(repo, banco, repoAuth, limitadorRate)
    rotasAuth(repoAuth, limitadorRate)
    routing {
        // Páginas legais públicas (sem login): o Google exige os links
        // na tela de consentimento OAuth. São rotas explícitas — e não
        // só arquivos estáticos — para que a URL seja exatamente
        // /privacidade e /termos; ficam ANTES do staticResources.
        get("/privacidade") { call.responderPaginaLegal("/static/privacidade.html") }
        get("/termos") { call.responderPaginaLegal("/static/termos.html") }
        // Verificação de domínio do Google Search Console (arquivo
        // HTML baixado no Console): pública, sem login — o Google
        // precisa acessar sem autenticação. Fica ANTES do
        // staticResources, como as páginas legais. O conteúdo é o
        // arquivo original, byte a byte, sem alteração.
        get("/googlea68731363b5e2388.html") {
            val texto = Application::class.java.getResource("/static/googlea68731363b5e2388.html")?.readText()
                ?: return@get call.respond(HttpStatusCode.NotFound)
            call.respondText(texto, ContentType.Text.Plain)
        }
        staticResources("/", "static")
    }
}

/** Serve uma página legal (HTML estático) lida do classpath. */
private suspend fun ApplicationCall.responderPaginaLegal(recurso: String) {
    val texto = Application::class.java.getResource(recurso)?.readText()
        ?: return respond(HttpStatusCode.NotFound)
    respondText(texto, ContentType.Text.Html)
}
