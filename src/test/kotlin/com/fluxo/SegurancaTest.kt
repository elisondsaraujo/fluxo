package com.fluxo

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.security.MessageDigest
import java.sql.DriverManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Testes das correções de segurança (auditoria 2026-12-07, itens
 * 1–16). Cobrem o que é testável em unidade; o comportamento nas
 * rotas HTTP (headers nas respostas, 429 do rate limit, lockout no
 * /login, trocar-senha/revogar-todas, anexo falsificado) é verificado
 * no e2e (`fluxo-e2e.py`).
 */
class SegurancaTest {
    private lateinit var banco: Banco
    private lateinit var repo: Repositorio
    private lateinit var repoAuth: RepositorioAuth

    @BeforeEach
    fun setup() {
        banco = Banco(":memory:")
        repo = Repositorio(banco)
        repoAuth = RepositorioAuth(banco)
    }

    @AfterEach
    fun fechar() {
        banco.fechar()
    }

    // ------------------------- 1. Headers de segurança -------------------------

    @Test
    fun `csp tem todas as diretivas, data no img-src e nenhum host externo`() {
        val csp = diretivasCsp()
        for (diretiva in listOf(
            "default-src 'self'",
            "script-src 'self' 'unsafe-inline'",
            "style-src 'self' 'unsafe-inline'",
            "img-src 'self' data:",
            "connect-src 'self'",
            "font-src 'self'",
            "object-src 'none'",
            "base-uri 'self'",
            "form-action 'self'",
            "frame-ancestors 'none'"
        )) {
            assertTrue(csp.contains(diretiva), "falta: $diretiva")
        }
        // `data:` no img-src é o que deixa o navegador pintar o fundo
        // de bolhas embutido na página (data:image/jpeg;base64): sem
        // ele a CSP bloqueia o background-image e só aparece o
        // gradiente de fallback — e `data:` em img-src é de baixo
        // risco, porque imagem não executa código.
        assertTrue(csp.contains("img-src 'self' data:"), "falta o data: no img-src")
        // Nenhum host externo na CSP: sem embeds, fontes, scripts ou
        // imagens de terceiros (a foto de fundo vai embutida em
        // base64 e os ícones/miniaturas são da própria origem).
        assertEquals(0, csp.split("https://").size - 1, "nenhum host https na CSP")
        assertFalse(csp.contains("http://"), "nenhum host http sem TLS na CSP")
    }

    @Test
    fun `headers de seguranca cobrem os cinco sem hsts`() {
        val headers = cabecalhosSeguranca()
        assertEquals("nosniff", headers["X-Content-Type-Options"])
        assertEquals("DENY", headers["X-Frame-Options"])
        assertEquals("no-referrer", headers["Referrer-Policy"])
        assertEquals(
            "camera=(), microphone=(), geolocation=()",
            headers["Permissions-Policy"]
        )
        assertTrue(headers.containsKey("Content-Security-Policy"))
        // HSTS NÃO vai no interceptor: o edge da Vercel já o injeta
        // em produção (verificado por curl) — duplicar seria errado.
        assertFalse(headers.containsKey("Strict-Transport-Security"))
    }

    // ------------------------- 2. IP do cliente (XFF) -------------------------

    @Test
    fun `ipDeXff usa o ultimo valor da cadeia e ignora os forjaveis`() {
        assertEquals("203.0.113.9", ipDeXff("1.2.3.4, 5.6.7.8, 203.0.113.9"))
        assertEquals("203.0.113.9", ipDeXff("1.2.3.4,203.0.113.9"))
        assertEquals("10.0.0.1", ipDeXff("10.0.0.1"))
        assertNull(ipDeXff(null))
        assertNull(ipDeXff(""))
        assertNull(ipDeXff("   "))
        assertEquals("203.0.113.9", ipDeXff("1.2.3.4, 203.0.113.9, "))
    }

    // ------------------------- 3. Cookie OAuth com Secure só em HTTPS -------------------------

    @Test
    fun `cookieStateSeguro so em https e nunca em http local`() {
        assertTrue(cookieStateSeguro("https://fluxo-elisonaraujos-projects.vercel.app"))
        assertTrue(cookieStateSeguro("https://exemplo.com"))
        assertFalse(cookieStateSeguro("http://localhost:8080"))
        assertFalse(cookieStateSeguro("http://192.168.0.10:8080"))
        assertFalse(cookieStateSeguro(""))
    }

    // ------------------------- Lote 3: sessão em cookie HttpOnly + CSRF -------------------------

    @Test
    fun `cookieSessao tem HttpOnly SameSite Lax Path e 7 dias`() {
        val cookie = cookieSessao("tok-abc", "http://localhost:8080")
        assertEquals("fluxo_sessao", cookie.name)
        assertEquals("tok-abc", cookie.value)
        assertEquals(604800, cookie.maxAge)
        assertEquals("/", cookie.path)
        assertTrue(cookie.httpOnly)
        assertFalse(cookie.secure)
        assertEquals("Lax", cookie.extensions["SameSite"])
    }

    @Test
    fun `cookieSessao e Secure em https e nunca em http`() {
        assertTrue(cookieSessao("t", "https://fluxo-elisonaraujos-projects.vercel.app").secure)
        assertFalse(cookieSessao("t", "http://localhost:8080").secure)
    }

    @Test
    fun `cookieSessaoExpirado apaga o cookie`() {
        val cookie = cookieSessaoExpirado("http://localhost:8080")
        assertEquals("fluxo_sessao", cookie.name)
        assertEquals("", cookie.value)
        assertEquals(0, cookie.maxAge)
        assertTrue(cookie.httpOnly)
        assertEquals("Lax", cookie.extensions["SameSite"])
    }

    @Test
    fun `cookieSeguro deriva da requisicao quando a base nao e https`() {
        // Base https: sempre Secure (comportamento anterior).
        assertTrue(cookieSeguro("https://exemplo.com", "http", null))
        // Sem APP_BASE_URL https, mas requisição HTTPS direta: Secure.
        assertTrue(cookieSeguro("http://localhost:8080", "https", null))
        // Atrás do proxy da Vercel: X-Forwarded-Proto https manda.
        assertTrue(cookieSeguro("http://localhost:8080", "http", "https"))
        assertTrue(cookieSeguro("http://localhost:8080", "http", "https, http"))
        // Tudo HTTP (desenvolvimento local): sem Secure, senão o
        // navegador descarta o cookie e o login quebra.
        assertFalse(cookieSeguro("http://localhost:8080", "http", null))
        assertFalse(cookieSeguro("http://localhost:8080", "http", "http"))
        assertFalse(cookieSeguro("", null, null))
        // O cookie de sessão respeita a decisão derivada.
        assertTrue(cookieSessao("t", "http://localhost:8080", seguro = true).secure)
        assertFalse(cookieSessao("t", "http://localhost:8080", seguro = false).secure)
    }

    @Test
    fun `aviso de remetente padrao nao vaza segredo`() {
        val aviso = EnvioEmail.avisoRemetentePadrao()
        assertTrue(aviso.contains("RESEND_FROM"))
        assertTrue(aviso.contains("onboarding@resend.dev"))
        assertFalse(aviso.contains("re_"))
        assertFalse(aviso.contains("RESEND_API_KEY="))
    }

    @Test
    fun `origemPermitida aceita ausente base e mesmo host e recusa o resto`() {
        val base = "https://fluxo-elisonaraujos-projects.vercel.app"
        assertTrue(origemPermitida(null, base, "fluxo-elisonaraujos-projects.vercel.app"))
        assertTrue(origemPermitida("", base, "fluxo-elisonaraujos-projects.vercel.app"))
        assertTrue(origemPermitida(base, base, "outro-host"))
        assertTrue(origemPermitida("$base/", base, "outro-host"))
        // Segundo domínio da Vercel: a origem bate com o Host servido.
        assertTrue(origemPermitida("https://fluxo-wheat-two.vercel.app", base, "fluxo-wheat-two.vercel.app"))
        // Origem de outro site, literal "null" e origem malformada.
        assertFalse(origemPermitida("https://evil.example.com", base, "fluxo-elisonaraujos-projects.vercel.app"))
        assertFalse(origemPermitida("null", base, "fluxo-elisonaraujos-projects.vercel.app"))
        assertFalse(origemPermitida("://quebrado", base, "fluxo-elisonaraujos-projects.vercel.app"))
        // Porta diferente no mesmo host não é a mesma origem.
        assertFalse(origemPermitida("http://localhost:9999", "http://localhost:8080", "localhost:8080"))
        assertTrue(origemPermitida("http://localhost:8080", "http://localhost:8080", "localhost:8080"))
        // Sem Host na requisição, só a base vale.
        assertFalse(origemPermitida("https://fluxo-wheat-two.vercel.app", base, null))
    }

    // ------------------------- 4. Bloqueio progressivo de login -------------------------

    @Test
    fun `lockout dispara em 5 10 e 20 falhas com duracoes progressivas`() {
        val email = "vitima@exemplo.com"
        assertNull(repoAuth.bloqueioLoginAte(email))
        repeat(4) {
            assertNull(repoAuth.registrarFalhaLogin(email))
            assertNull(repoAuth.bloqueioLoginAte(email))
        }
        // 5ª falha → 5 min.
        val ate5 = repoAuth.registrarFalhaLogin(email)!!
        assertTrue(ate5 - System.currentTimeMillis() in 4 * 60_000..5 * 60_000)
        assertEquals(ate5, repoAuth.bloqueioLoginAte(email))
        assertEquals(5, repoAuth.buscarTentativaLogin(email)!!.falhas)
        repeat(4) { repoAuth.registrarFalhaLogin(email) }
        // 9ª falha ainda no patamar de 5 min.
        assertTrue(repoAuth.bloqueioLoginAte(email)!! - System.currentTimeMillis() <= 5 * 60_000 + 5_000)
        // 10ª falha → 15 min.
        val ate10 = repoAuth.registrarFalhaLogin(email)!!
        assertTrue(ate10 - System.currentTimeMillis() in 14 * 60_000..15 * 60_000)
        repeat(9) { repoAuth.registrarFalhaLogin(email) }
        // 20ª falha → 60 min.
        val ate20 = repoAuth.registrarFalhaLogin(email)!!
        assertTrue(ate20 - System.currentTimeMillis() in 59 * 60_000..60 * 60_000)
        assertEquals(20, repoAuth.buscarTentativaLogin(email)!!.falhas)
        // Acima de 20, cada erro renova os 60 min.
        val ate21 = repoAuth.registrarFalhaLogin(email)!!
        assertTrue(ate21 - System.currentTimeMillis() in 59 * 60_000..60 * 60_000)
    }

    @Test
    fun `lockout libera apos expirar e sucesso zera o contador`() {
        val email = "vitima@exemplo.com"
        repeat(5) { repoAuth.registrarFalhaLogin(email) }
        assertNotNull(repoAuth.bloqueioLoginAte(email))
        // Expira o bloqueio no banco: a conta volta a poder tentar.
        banco.conexao.prepareStatement(
            "UPDATE tentativas_login SET bloqueado_ate = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 1_000)
            stmt.executeUpdate()
        }
        assertNull(repoAuth.bloqueioLoginAte(email))
        // A linha continua no banco até a próxima falha — é nela que o
        // contador decai (ver `lockout decai apos expirar`): o sucesso zera.
        assertEquals(5, repoAuth.buscarTentativaLogin(email)!!.falhas)
        repoAuth.limparFalhasLogin(email)
        assertNull(repoAuth.buscarTentativaLogin(email))
        assertNull(repoAuth.bloqueioLoginAte(email))
        // O bloqueio guarda só o hash do e-mail, nunca o e-mail.
        repeat(5) { repoAuth.registrarFalhaLogin(email) }
        val linha = repoAuth.buscarTentativaLogin(email)!!
        assertEquals(Tokens.hash(email), linha.emailHash)
        assertFalse(linha.emailHash.contains("@"))
    }

    @Test
    fun `lockout decai apos expirar - falha antiga nao re-bloqueia por 60 min`() {
        val email = "vitima@exemplo.com"
        repeat(20) { repoAuth.registrarFalhaLogin(email) }
        assertEquals(20, repoAuth.buscarTentativaLogin(email)!!.falhas)
        assertTrue(repoAuth.bloqueioLoginAte(email)!! - System.currentTimeMillis() in 59 * 60_000..60 * 60_000)
        // Envelhece a linha no banco: bloqueio expirado há 61 min.
        banco.conexao.prepareStatement(
            "UPDATE tentativas_login SET bloqueado_ate = ?, atualizado_em = ?"
        ).use { stmt ->
            val passado = System.currentTimeMillis() - 61 * 60_000
            stmt.setLong(1, passado)
            stmt.setLong(2, passado)
            stmt.executeUpdate()
        }
        assertNull(repoAuth.bloqueioLoginAte(email))
        // Uma única falha nova NÃO trava por 60 min: o contador recomeçou.
        assertNull(repoAuth.registrarFalhaLogin(email))
        assertNull(repoAuth.bloqueioLoginAte(email))
        assertEquals(1, repoAuth.buscarTentativaLogin(email)!!.falhas)
    }

    @Test
    fun `lockout decai quando o bloqueio expira mesmo com falha recente`() {
        val email = "vitima@exemplo.com"
        repeat(5) { repoAuth.registrarFalhaLogin(email) }
        assertNotNull(repoAuth.bloqueioLoginAte(email))
        // Expira só o bloqueio (a última falha foi agora há pouco).
        banco.conexao.prepareStatement(
            "UPDATE tentativas_login SET bloqueado_ate = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 1_000)
            stmt.executeUpdate()
        }
        assertNull(repoAuth.bloqueioLoginAte(email))
        // A próxima falha recomeça do zero — não re-bloqueia por 5 min.
        assertNull(repoAuth.registrarFalhaLogin(email))
        assertNull(repoAuth.bloqueioLoginAte(email))
        assertEquals(1, repoAuth.buscarTentativaLogin(email)!!.falhas)
    }

    @Test
    fun `lockout decai apos 60 min sem falha - contador recomeca do zero`() {
        val email = "vitima@exemplo.com"
        repeat(4) { repoAuth.registrarFalhaLogin(email) }
        assertEquals(4, repoAuth.buscarTentativaLogin(email)!!.falhas)
        assertNull(repoAuth.bloqueioLoginAte(email))
        // Envelhece a última falha: 61 min sem tentativa.
        banco.conexao.prepareStatement(
            "UPDATE tentativas_login SET atualizado_em = ?"
        ).use { stmt ->
            stmt.setLong(1, System.currentTimeMillis() - 61 * 60_000)
            stmt.executeUpdate()
        }
        // A 5ª falha NÃO bloqueia: as 4 antigas não contam mais.
        assertNull(repoAuth.registrarFalhaLogin(email))
        assertNull(repoAuth.bloqueioLoginAte(email))
        assertEquals(1, repoAuth.buscarTentativaLogin(email)!!.falhas)
    }

    // ------------------------- 5. Revogar todas exceto a atual -------------------------

    @Test
    fun `revogarSessoesExceto mantem a atual e mata as demais`() {
        val id = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val atual = repoAuth.criarSessao(id)
        val outra1 = repoAuth.criarSessao(id)
        val outra2 = repoAuth.criarSessao(id)
        val outroUsuario = repoAuth.criarUsuarioEmail("bob@exemplo.com", Senhas.hash("senha-boa-456"))!!
        val alheia = repoAuth.criarSessao(outroUsuario)
        assertEquals(2, repoAuth.revogarSessoesExceto(id, atual))
        assertNotNull(repoAuth.buscarSessao(atual))
        assertNull(repoAuth.buscarSessao(outra1))
        assertNull(repoAuth.buscarSessao(outra2))
        // Sessão de outro usuário não é tocada.
        assertNotNull(repoAuth.buscarSessao(alheia))
        assertEquals(0, repoAuth.revogarSessoesExceto(id, atual))
    }

    // ------------------------- 6. Migração v6 -------------------------

    @Test
    fun `migracao v5 para v9 cria tentativas_login e salt sem perder dados`() {
        val arquivo = File.createTempFile("fluxo-v5-", ".db")
        try {
            DriverManager.getConnection("jdbc:sqlite:${arquivo.absolutePath}").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate(
                        "CREATE TABLE quadros (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "nome TEXT NOT NULL, cor TEXT NOT NULL DEFAULT '#0079bf', " +
                            "arquivado INTEGER NOT NULL DEFAULT 0, usuario_id INTEGER, " +
                            "created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE colunas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "quadro_id INTEGER NOT NULL REFERENCES quadros(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE cartoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "coluna_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, descricao TEXT NOT NULL DEFAULT '', " +
                            "prioridade TEXT NOT NULL DEFAULT 'media', data_limite TEXT, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE subtarefas (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "titulo TEXT NOT NULL, concluida INTEGER NOT NULL DEFAULT 0, " +
                            "posicao INTEGER NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE comentarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "texto TEXT NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE anexos (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "cartao_id INTEGER NOT NULL REFERENCES cartoes(id) ON DELETE CASCADE, " +
                            "nome TEXT NOT NULL, tipo_mime TEXT NOT NULL DEFAULT 'application/octet-stream', " +
                            "tamanho INTEGER NOT NULL, conteudo BLOB NOT NULL, created_at INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE usuarios (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL UNIQUE, nome TEXT, senha_hash TEXT, " +
                            "provider TEXT NOT NULL DEFAULT 'email', provider_id TEXT, " +
                            "email_verificado INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, " +
                            "UNIQUE(provider, provider_id))"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE sessoes (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "usuario_id INTEGER NOT NULL REFERENCES usuarios(id) ON DELETE CASCADE, " +
                            "token_hash TEXT NOT NULL UNIQUE, created_at INTEGER NOT NULL, " +
                            "expira_em INTEGER NOT NULL)"
                    )
                    // Tabela v5 SEM a coluna salt (formato antigo).
                    stmt.executeUpdate(
                        "CREATE TABLE codigos_verificacao (id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                            "email TEXT NOT NULL, codigo_hash TEXT NOT NULL, " +
                            "tentativas INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL, " +
                            "expira_em INTEGER NOT NULL)"
                    )
                    stmt.executeUpdate(
                        "CREATE TABLE oauth_states (state_hash TEXT PRIMARY KEY, criado_em INTEGER NOT NULL)"
                    )
                    // Código legado vivo (hash sem salt, expira em 10 min).
                    val agora = System.currentTimeMillis()
                    val hashLegado = MessageDigest.getInstance("SHA-256")
                        .digest("123456".toByteArray(Charsets.UTF_8))
                        .joinToString("") { "%02x".format(it) }
                    stmt.executeUpdate(
                        "INSERT INTO codigos_verificacao (email, codigo_hash, tentativas, created_at, expira_em) " +
                            "VALUES ('legado@exemplo.com', '$hashLegado', 0, $agora, ${agora + 10 * 60_000})"
                    )
                    stmt.executeUpdate("PRAGMA user_version = 5")
                }
            }
            val bancoV6 = Banco(arquivo.absolutePath)
            try {
                val repoAuthV6 = RepositorioAuth(bancoV6)
                bancoV6.conexao.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(9, rs.getInt(1))
                    }
                    stmt.executeQuery(
                        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'tentativas_login'"
                    ).use { rs ->
                        assertTrue(rs.next())
                        assertEquals(1, rs.getInt(1))
                    }
                    stmt.executeQuery("PRAGMA table_info(codigos_verificacao)").use { rs ->
                        val colunas = mutableListOf<String>()
                        while (rs.next()) colunas += rs.getString("name")
                        assertTrue(colunas.contains("salt"))
                    }
                }
                // O código legado (salt NULL) continua válido pelo hash
                // sem salt até expirar — a migração não invalida nada.
                assertTrue(repoAuthV6.validarCodigo("legado@exemplo.com", "123456"))
            } finally {
                bancoV6.fechar()
            }
        } finally {
            arquivo.delete()
        }
    }

    // ------------------------- 7. Hash do código com salt -------------------------

    @Test
    fun `codigo salvo tem salt e o hash antigo nao reverte o codigo novo`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        val salvo = repoAuth.buscarCodigo(email)!!
        assertNotNull(salvo.salt)
        assertTrue(salvo.salt!!.length == 32)
        // O hash guardado NÃO é o SHA-256 puro do código: um dicionário
        // de 900 mil valores não reverte o código novo.
        val hashSemSalt = MessageDigest.getInstance("SHA-256")
            .digest(codigo.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertFalse(salvo.codigoHash == hashSemSalt)
        assertEquals(Codigos.hash(codigo, salvo.salt), salvo.codigoHash)
        // E o código continua validando normalmente.
        assertTrue(repoAuth.validarCodigo(email, codigo))
        // Dois códigos para o mesmo e-mail (em sequência) têm salts
        // diferentes — cada código exige o seu próprio dicionário.
        val codigo2 = repoAuth.salvarCodigo(email)
        val salvo2 = repoAuth.buscarCodigo(email)!!
        assertFalse(salvo2.salt == salvo.salt)
        assertTrue(repoAuth.validarCodigo(email, codigo2))
    }

    // ------------------------- 8. Sessão de 7 dias -------------------------

    @Test
    fun `sessao dura 7 dias e nao 30`() {
        assertEquals(7L * 24 * 60 * 60 * 1000, RepositorioAuth.DURACAO_SESSAO_MS)
        val id = repoAuth.criarUsuarioEmail("ana@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val antes = System.currentTimeMillis()
        val token = repoAuth.criarSessao(id)
        val sessao = repoAuth.buscarSessao(token)!!
        assertTrue(sessao.expiraEm - sessao.createdAt == 7L * 24 * 60 * 60 * 1000)
        assertTrue(sessao.expiraEm - antes in 7L * 24 * 60 * 60 * 1000..7L * 24 * 60 * 60 * 1000 + 5_000)
    }

    // ------------------------- 9. Consumo atômico do código -------------------------

    @Test
    fun `consumo atomico do codigo vale uma vez so`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        assertTrue(repoAuth.consumirCodigoAtomico(email, codigo))
        // Segundo uso (paralelo ou replay) falha: a linha já sumiu.
        assertFalse(repoAuth.consumirCodigoAtomico(email, codigo))
        assertNull(repoAuth.buscarCodigo(email))
    }

    @Test
    fun `consumo atomico com codigo errado incrementa tentativas sem consumir`() {
        val email = "ana@exemplo.com"
        val codigo = repoAuth.salvarCodigo(email)
        assertFalse(repoAuth.consumirCodigoAtomico(email, "000000"))
        assertEquals(1, repoAuth.buscarCodigo(email)!!.tentativas)
        assertTrue(repoAuth.consumirCodigoAtomico(email, codigo))
        // Após 5 erros, nem o código certo passa.
        val codigo2 = repoAuth.salvarCodigo(email)
        repeat(5) { assertFalse(repoAuth.consumirCodigoAtomico(email, "000000")) }
        assertFalse(repoAuth.consumirCodigoAtomico(email, codigo2))
    }

    // ------------------------- 11. Autorização dentro do repositório -------------------------

    private fun hierarquiaDeTeste(usuarioId: Long): Map<String, Long> {
        val quadro = repo.criarQuadroPara(usuarioId, "Quadro A", "branco", "#0079bf")
        val coluna = quadro.colunas[0]
        val cartao = repo.criarCartao(coluna.id, "Tarefa", "", "media", null)!!
        val sub = repo.criarSubtarefa(cartao.id, "Passo")!!
        val com = repo.criarComentario(cartao.id, "Oi")!!
        val anexo = repo.criarAnexo(cartao.id, "guia.txt", "text/plain", "texto".toByteArray())!!
        return mapOf(
            "quadro" to quadro.id, "coluna" to coluna.id, "cartao" to cartao.id,
            "subtarefa" to sub.id, "comentario" to com.id, "anexo" to anexo.id
        )
    }

    @Test
    fun `usuario B nao escreve em nada de A nem pelo repositorio`() {
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val idB = repoAuth.criarUsuarioEmail("b@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val ids = hierarquiaDeTeste(idA)
        // Cada escrita com o id de B falha — sem tocar nos dados de A.
        assertFalse(repo.renomearQuadro(ids["quadro"]!!, "Roubado", null, null, idB))
        assertFalse(repo.excluirQuadro(ids["quadro"]!!, idB))
        assertNull(repo.criarColuna(ids["quadro"]!!, "Coluna B", idB))
        assertFalse(repo.editarColuna(ids["coluna"]!!, "Roubada", null, idB))
        assertFalse(repo.excluirColuna(ids["coluna"]!!, idB))
        assertNull(repo.criarCartao(ids["coluna"]!!, "Cartão B", "", "media", null, idB))
        assertFalse(repo.editarCartao(ids["cartao"]!!, "Roubado", null, null, null, false, idB))
        assertFalse(repo.excluirCartao(ids["cartao"]!!, idB))
        assertNull(repo.moverCartao(ids["cartao"]!!, ids["coluna"]!!, 0, idB))
        assertNull(repo.criarSubtarefa(ids["cartao"]!!, "Sub B", idB))
        assertFalse(repo.editarSubtarefa(ids["subtarefa"]!!, "Roubada", null, null, idB))
        assertNull(repo.alternarSubtarefa(ids["subtarefa"]!!, idB))
        assertFalse(repo.excluirSubtarefa(ids["subtarefa"]!!, idB))
        assertNull(repo.criarComentario(ids["cartao"]!!, "Comentário B", idB))
        assertFalse(repo.excluirComentario(ids["comentario"]!!, idB))
        assertNull(repo.criarAnexo(ids["cartao"]!!, "b.txt", "text/plain", "x".toByteArray(), idB))
        assertFalse(repo.excluirAnexo(ids["anexo"]!!, idB))
        // Nada de A mudou.
        val quadro = repo.buscarQuadroPara(ids["quadro"]!!, idA)!!
        assertEquals("Quadro A", quadro.nome)
        assertEquals(1, quadro.colunas[0].cartoes.size)
        assertEquals("Tarefa", quadro.colunas[0].cartoes[0].titulo)
        assertEquals(1, repo.listarSubtarefas(ids["cartao"]!!)!!.size)
        assertEquals(1, repo.listarComentarios(ids["cartao"]!!)!!.size)
        assertEquals(1, repo.listarAnexos(ids["cartao"]!!)!!.size)
    }

    @Test
    fun `usuario A continua escrevendo no que e dele com usuarioId`() {
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val ids = hierarquiaDeTeste(idA)
        assertTrue(repo.renomearQuadro(ids["quadro"]!!, "Quadro A2", null, null, idA))
        assertNotNull(repo.criarColuna(ids["quadro"]!!, "Extra", idA))
        assertTrue(repo.editarColuna(ids["coluna"]!!, "A fazer!", null, idA))
        assertNotNull(repo.criarCartao(ids["coluna"]!!, "Outro", "", "media", null, idA))
        assertTrue(repo.editarCartao(ids["cartao"]!!, "Tarefa 2", null, null, null, false, idA))
        assertNotNull(repo.moverCartao(ids["cartao"]!!, ids["coluna"]!!, 0, idA))
        assertNotNull(repo.criarSubtarefa(ids["cartao"]!!, "Passo 2", idA))
        assertTrue(repo.editarSubtarefa(ids["subtarefa"]!!, "Passo 2", null, null, idA))
        assertNotNull(repo.alternarSubtarefa(ids["subtarefa"]!!, idA))
        assertNotNull(repo.criarComentario(ids["cartao"]!!, "Mais um", idA))
        assertNotNull(repo.criarAnexo(ids["cartao"]!!, "outro.txt", "text/plain", "y".toByteArray(), idA))
        assertTrue(repo.excluirComentario(ids["comentario"]!!, idA))
        assertTrue(repo.excluirAnexo(ids["anexo"]!!, idA))
        assertTrue(repo.excluirSubtarefa(ids["subtarefa"]!!, idA))
        assertTrue(repo.excluirCartao(ids["cartao"]!!, idA))
        assertTrue(repo.excluirColuna(ids["coluna"]!!, idA))
        assertTrue(repo.excluirQuadro(ids["quadro"]!!, idA))
    }

    // ------------------------- 12. Anexos — magic bytes -------------------------

    @Test
    fun `detectarTipo reconhece os tipos da allowlist pelos bytes`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        assertEquals("image/png", Anexos.detectarTipo(png, "foto.png"))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2)
        assertEquals("image/jpeg", Anexos.detectarTipo(jpeg, "foto.jpg"))
        assertEquals("image/gif", Anexos.detectarTipo("GIF89aXXXX".toByteArray(), "anim.gif"))
        assertEquals("image/gif", Anexos.detectarTipo("GIF87aXXXX".toByteArray(), "anim.gif"))
        val webp = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "WEBP".toByteArray() + byteArrayOf(1, 2)
        assertEquals("image/webp", Anexos.detectarTipo(webp, "foto.webp"))
        assertEquals("application/pdf", Anexos.detectarTipo("%PDF-1.7 resto".toByteArray(), "doc.pdf"))
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3)
        assertEquals("application/zip", Anexos.detectarTipo(zip, "arq.zip"))
        assertEquals(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            Anexos.detectarTipo(zip, "planilha.xlsx")
        )
        assertEquals("text/plain", Anexos.detectarTipo("conteudo do guia".toByteArray(), "guia.txt"))
        assertEquals("text/markdown", Anexos.detectarTipo("# titulo".toByteArray(), "nota.md"))
        assertEquals("text/csv", Anexos.detectarTipo("a;b;c\n1;2;3".toByteArray(), "dados.csv"))
        assertEquals("application/json", Anexos.detectarTipo("{\"a\": 1}".toByteArray(), "dados.json"))
    }

    @Test
    fun `disposicao e inline so para imagem e pdf e attachment para o resto`() {
        for (mime in listOf("image/png", "image/jpeg", "image/gif", "image/webp", "application/pdf")) {
            assertEquals("inline", Anexos.disposicao(mime), mime)
        }
        for (mime in listOf("text/plain", "text/csv", "application/json", "application/zip",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")) {
            assertEquals("attachment", Anexos.disposicao(mime), mime)
        }
        // MIME fora da allowlist (linha antiga) nunca abre inline.
        assertEquals("attachment", Anexos.disposicao("text/html"))
        assertEquals("attachment", Anexos.disposicao("image/svg+xml"))
        assertEquals("attachment", Anexos.disposicao("application/octet-stream"))
    }

    @Test
    fun `detectarTipo recusa conteudo falsificado ou fora da allowlist`() {
        // HTML disfarçado de PNG (o ataque do item 12).
        val html = "<html><script>alert(1)</script></html>".toByteArray()
        assertNull(Anexos.detectarTipo(html, "foto.png"))
        assertNull(Anexos.detectarTipo(html, "pagina.html"))
        // PNG com extensão .html também é recusado? Não — o tipo vem
        // dos bytes: PNG de verdade é image/png qualquer que seja a
        // extensão. O que é recusado é conteúdo que não casa.
        // ZIP com extensão não permitida.
        val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3)
        assertNull(Anexos.detectarTipo(zip, "arq.html"))
        assertNull(Anexos.detectarTipo(zip, "arq.exe"))
        assertNull(Anexos.detectarTipo(zip, "arq"))
        // Texto com bytes inválidos em UTF-8 não é texto.
        assertNull(Anexos.detectarTipo(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x41), "guia.txt"))
        // Texto com byte NUL (binário disfarçado).
        assertNull(Anexos.detectarTipo("texto\u0000binario".toByteArray(), "guia.txt"))
        // SVG (XML com script) não está na allowlist.
        assertNull(Anexos.detectarTipo("<svg onload=alert(1)>".toByteArray(), "img.svg"))
        // Executável / Office antigo (OLE) não está na allowlist.
        assertNull(Anexos.detectarTipo(byteArrayOf(0x4D, 0x5A, 0x90.toByte(), 0x00), "prog.exe"))
        assertNull(Anexos.detectarTipo(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte()), "doc.doc"))
        // Arquivo vazio não casa com nada.
        assertNull(Anexos.detectarTipo(ByteArray(0), "vazio.txt"))
    }

    @Test
    fun `download serve octet-stream fora da allowlist`() {
        assertEquals("image/png", Anexos.mimeParaDownload("image/png"))
        assertEquals("text/plain", Anexos.mimeParaDownload("text/plain"))
        // MIME gravado pelo cliente antes da v6 (arbitrário).
        assertEquals("application/octet-stream", Anexos.mimeParaDownload("text/html"))
        assertEquals("application/octet-stream", Anexos.mimeParaDownload("application/x-msdownload"))
        assertEquals("application/octet-stream", Anexos.mimeParaDownload("image/svg+xml"))
        assertEquals("application/octet-stream", Anexos.mimeParaDownload(""))
    }

    // ------------------------- 14. Piso de iterações -------------------------

    @Test
    fun `senha com menos de 100 mil iteracoes nao valida`() {
        val fraco = Senhas.hash("senha-boa-123", 50_000)
        assertEquals(50_000, Senhas.iteracoesDe(fraco))
        assertFalse(Senhas.verificar("senha-boa-123", fraco))
        val noPiso = Senhas.hash("senha-boa-123", 100_000)
        assertTrue(Senhas.verificar("senha-boa-123", noPiso))
        assertFalse(Senhas.verificar("senha-errada-123", noPiso))
        // O hash padrão (600 mil) continua validando.
        assertTrue(Senhas.verificar("senha-boa-123", Senhas.hash("senha-boa-123")))
    }

    // ------------------------- 15. Excluir conta -------------------------

    /** Contagem direta no banco, para as tabelas sem lookup público. */
    private fun contar(sql: String): Int = banco.conexao.createStatement().use { stmt ->
        stmt.executeQuery(sql).use { rs -> rs.next(); rs.getInt(1) }
    }

    @Test
    fun `excluirConta apaga todos os dados do usuario`() {
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val token = repoAuth.criarSessao(idA)
        repoAuth.salvarCodigo("a@exemplo.com")
        repeat(2) { repoAuth.registrarFalhaLogin("a@exemplo.com") }
        val limitador = LimitadorRate(banco)
        assertTrue(limitador.tentar("escrita:usuario:$idA", 300, 15 * 60 * 1000))
        assertTrue(limitador.tentar("auth:ip-email:1.2.3.4:a@exemplo.com", 10, 15 * 60 * 1000))
        val ids = hierarquiaDeTeste(idA)
        // Sanidade: tudo existe antes da exclusão.
        assertNotNull(repoAuth.buscarUsuarioPorId(idA))
        assertNotNull(repoAuth.buscarSessao(token))
        assertNotNull(repoAuth.buscarCodigo("a@exemplo.com"))
        assertNotNull(repoAuth.buscarTentativaLogin("a@exemplo.com"))
        assertNotNull(repo.buscarQuadroPara(ids["quadro"]!!, idA))
        assertTrue(repoAuth.excluirConta(idA))
        // Tudo sumiu: conta, sessão, código, bloqueio, quadros (e os
        // filhos em cascata) e os baldes de rate limit da conta.
        assertNull(repoAuth.buscarUsuarioPorId(idA))
        assertNull(repoAuth.buscarUsuarioPorEmail("a@exemplo.com"))
        assertNull(repoAuth.buscarSessao(token))
        assertNull(repoAuth.buscarCodigo("a@exemplo.com"))
        assertNull(repoAuth.buscarTentativaLogin("a@exemplo.com"))
        assertNull(repo.buscarQuadroPara(ids["quadro"]!!, idA))
        assertNull(repo.buscarCartao(ids["cartao"]!!))
        assertEquals(0, contar("SELECT COUNT(*) FROM subtarefas"))
        assertEquals(0, contar("SELECT COUNT(*) FROM comentarios"))
        assertEquals(0, contar("SELECT COUNT(*) FROM anexos"))
        assertEquals(0, contar("SELECT COUNT(*) FROM limites_rate"))
    }

    @Test
    fun `excluirConta nao apaga dados de outro usuario`() {
        val idA = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val tokenA = repoAuth.criarSessao(idA)
        hierarquiaDeTeste(idA)
        val idB = repoAuth.criarUsuarioEmail("b@exemplo.com", Senhas.hash("senha-boa-456"))!!
        val tokenB = repoAuth.criarSessao(idB)
        val idsB = hierarquiaDeTeste(idB)
        assertTrue(repoAuth.excluirConta(idA))
        assertNull(repoAuth.buscarUsuarioPorId(idA))
        assertNull(repoAuth.buscarSessao(tokenA))
        // B intacto: conta, sessão, quadro, cartão e filhos.
        assertNotNull(repoAuth.buscarUsuarioPorId(idB))
        assertNotNull(repoAuth.buscarSessao(tokenB))
        assertNotNull(repo.buscarQuadroPara(idsB["quadro"]!!, idB))
        assertNotNull(repo.buscarCartao(idsB["cartao"]!!))
        assertEquals(1, contar("SELECT COUNT(*) FROM subtarefas"))
        assertEquals(1, contar("SELECT COUNT(*) FROM comentarios"))
        assertEquals(1, contar("SELECT COUNT(*) FROM anexos"))
    }

    @Test
    fun `sessao morre com a conta excluida`() {
        val id = repoAuth.criarUsuarioEmail("a@exemplo.com", Senhas.hash("senha-boa-123"))!!
        val token = repoAuth.criarSessao(id)
        assertNotNull(repoAuth.buscarSessao(token))
        assertTrue(repoAuth.excluirConta(id))
        assertNull(repoAuth.buscarSessao(token))
    }

    @Test
    fun `excluirConta de usuario inexistente devolve false`() {
        assertFalse(repoAuth.excluirConta(999999))
    }

    // ------------------- Guarda anti-flood (DDoS/abuso) -------------------

    @Test
    fun `guarda anti-flood deixa passar abaixo do limiar e barra acima com retry-after`() {
        var agora = 1_000_000L
        val guarda = GuardaAntiFlood(limitePorJanela = 5, janelaMs = 60_000, relogio = { agora })
        repeat(5) {
            assertTrue(guarda.tentar("203.0.113.1").permitido, "tentativa ${it + 1} devia passar")
        }
        val barrada = guarda.tentar("203.0.113.1")
        assertFalse(barrada.permitido, "a 6ª na mesma janela devia barrar")
        // Janela cheia no início: faltam ~60 s para virar.
        assertEquals(60, barrada.retryAfterSegundos)
        agora += 30_000
        val aindaBarrada = guarda.tentar("203.0.113.1")
        assertFalse(aindaBarrada.permitido)
        assertEquals(30, aindaBarrada.retryAfterSegundos)
    }

    @Test
    fun `guarda anti-flood nao mistura ips e a janela expirada libera`() {
        var agora = 2_000_000L
        val guarda = GuardaAntiFlood(limitePorJanela = 2, janelaMs = 60_000, relogio = { agora })
        assertTrue(guarda.tentar("203.0.113.1").permitido)
        assertTrue(guarda.tentar("203.0.113.1").permitido)
        assertFalse(guarda.tentar("203.0.113.1").permitido)
        // Outro IP (outro NAT/usuário) não é afetado pelo flood do primeiro.
        assertTrue(guarda.tentar("203.0.113.2").permitido)
        assertTrue(guarda.tentar("203.0.113.2").permitido)
        // Janela virou: o primeiro IP volta a passar.
        agora += 60_000
        assertTrue(guarda.tentar("203.0.113.1").permitido)
    }

    @Test
    fun `guarda anti-flood tem balde proprio para o health`() {
        val guarda = GuardaAntiFlood(
            limitePorJanela = 1,
            janelaMs = 60_000,
            limiteSaudePorJanela = 3,
            relogio = { 3_000_000L }
        )
        assertTrue(guarda.tentar("203.0.113.1").permitido)
        assertFalse(guarda.tentar("203.0.113.1").permitido)
        // O /health do mesmo IP não é barrado pelo estouro do balde
        // geral — e tem teto próprio (monitoramento não derruba, mas
        // flood no ping também não passa livre).
        repeat(3) { assertTrue(guarda.tentarSaude("203.0.113.1").permitido) }
        assertFalse(guarda.tentarSaude("203.0.113.1").permitido)
    }

    @Test
    fun `limite de corpo separa json de upload de anexo`() {
        assertEquals(MAX_CORPO_JSON_BYTES, limiteCorpoPara("/api/quadros"))
        assertEquals(MAX_CORPO_JSON_BYTES, limiteCorpoPara("/api/auth/login"))
        // Upload mantém o teto multipart de 6 MiB (com folga), para
        // não quebrar anexo legítimo de 5 MiB.
        val upload = limiteCorpoPara("/api/cartoes/42/anexos")!!
        assertTrue(upload > Validacao.MAX_ANEXO_BYTES, "upload legítimo não pode ser cortado")
        assertTrue(upload <= Validacao.MAX_MULTIPART_TOTAL_BYTES + MAX_CORPO_JSON_BYTES)
        // Fora da API não há teto aqui (páginas/estáticos são GET).
        assertNull(limiteCorpoPara("/privacidade"))
        assertNull(limiteCorpoPara("/fluxo.js"))
    }

    @Test
    fun `cache-control nunca cacheia api e revalida html js e css`() {
        assertEquals("no-store", cacheControlPara("/api/quadros"))
        assertEquals("no-store", cacheControlPara("/api/auth/eu"))
        assertEquals("no-store", cacheControlPara("/health"))
        assertEquals("no-cache", cacheControlPara("/"))
        assertEquals("no-cache", cacheControlPara("/fluxo.js"))
        assertEquals("no-cache", cacheControlPara("/fluxo.css"))
        assertEquals("no-cache", cacheControlPara("/privacidade"))
        assertEquals("no-cache", cacheControlPara("/termos"))
        assertEquals("no-cache, must-revalidate", cacheControlPara("/sw.js"))
        assertEquals("public, max-age=3600", cacheControlPara("/manifest.json"))
        assertEquals("public, max-age=86400", cacheControlPara("/icon-192.png"))
        assertEquals("public, max-age=86400", cacheControlPara("/icon-maskable-512.png"))
        assertNull(cacheControlPara("/googlea68731363b5e2388.html"))
    }
}
