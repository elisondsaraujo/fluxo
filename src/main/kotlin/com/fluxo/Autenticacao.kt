package com.fluxo

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Hashtable
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.naming.directory.InitialDirContext

/**
 * Núcleo de autenticação do Fluxo — mesmo desenho do app irmão Vendi
 * (Ktor + SQLite/Postgres). Tudo aqui usa só o que o JDK já tem
 * (javax.crypto, java.security, java.net) — nenhuma dependência nova.
 * As funções são puras (sem acesso ao banco nem à rede, exceto a
 * checagem de MX) para poderem ser testadas sem subir o servidor.
 */

/**
 * Senhas com PBKDF2-HMAC-SHA256, 600.000 iterações (recomendação atual
 * do OWASP Password Storage Cheat Sheet). Custa ~250–400 ms por hash
 * nesta VM — aceitável num login — e o teto de 128 caracteres no
 * cadastro impede que o custo vire DoS de CPU.
 */
object Senhas {
    const val ITERACOES = 600_000
    private const val TAMANHO_SALT = 16
    private const val TAMANHO_HASH = 32

    /** Teto de senha no cadastro (checado ANTES da consulta MX, lenta). */
    const val MAX_CADASTRO = 128

    /** Teto no login: maior que o do cadastro para não trancar contas legadas. */
    const val MAX_LOGIN = 1024

    /**
     * Piso de iterações aceito na verificação: um hash gravado com
     * menos iterações que isso (ex.: importado de um sistema antigo ou
     * forjado numa linha adulterada) é recusado — o custo baixo
     * permitiria força bruta barata contra a senha.
     */
    const val MIN_ITERACOES_ACEITAS = 100_000

    /** Erro de tamanho da senha no cadastro, ou null quando ok. */
    fun erroTamanhoCadastro(senha: String): String? = when {
        senha.length < 8 -> "A senha deve ter no mínimo 8 caracteres."
        senha.length > MAX_CADASTRO -> "A senha deve ter no máximo 128 caracteres."
        else -> null
    }

    /** Senhas acima do teto de login são recusadas com o 401 genérico. */
    fun aceitaNoLogin(senha: String): Boolean = senha.length <= MAX_LOGIN

    /** Formato: `pbkdf2$<iteracoes>$<salt_base64>$<hash_base64>`. */
    fun hash(senha: String): String = hash(senha, ITERACOES)

    fun hash(senha: String, iteracoes: Int): String {
        val salt = ByteArray(TAMANHO_SALT).also { SecureRandom().nextBytes(it) }
        val hash = derivar(senha, salt, iteracoes)
        val enc = Base64.getEncoder()
        return "pbkdf2\$$iteracoes\$${enc.encodeToString(salt)}\$${enc.encodeToString(hash)}"
    }

    /** Quantas iterações tem o hash guardado, ou null quando inválido. */
    fun iteracoesDe(armazenado: String): Int? {
        val partes = armazenado.split("$")
        if (partes.size != 4 || partes[0] != "pbkdf2") return null
        return partes[1].toIntOrNull()
    }

    /**
     * Hash falso para equalizar o tempo do login: quando o usuário não
     * existe (ou não tem senha — conta OAuth), roda o PBKDF2 com o mesmo
     * custo do hash real antes do 401 genérico. Sem ele, o login de
     * e-mail inexistente respondia sem gastar CPU e a diferença de tempo
     * revelava quais e-mails têm conta. O resultado é descartado.
     */
    fun hashFalso(senha: String) {
        derivar(senha, ByteArray(TAMANHO_SALT) { 0x5A }, ITERACOES)
    }

    fun verificar(senha: String, armazenado: String): Boolean {
        return try {
            val partes = armazenado.split("$")
            if (partes.size != 4 || partes[0] != "pbkdf2") return false
            val iteracoes = partes[1].toInt()
            // Piso de iterações: hash fraco não valida, mesmo com a
            // senha certa (ver MIN_ITERACOES_ACEITAS).
            if (iteracoes < MIN_ITERACOES_ACEITAS) return false
            val dec = Base64.getDecoder()
            val salt = dec.decode(partes[2])
            val esperado = dec.decode(partes[3])
            val calculado = derivar(senha, salt, iteracoes)
            // Comparação em tempo constante para não vazar o hash por timing.
            MessageDigest.isEqual(esperado, calculado)
        } catch (e: Exception) {
            false
        }
    }

    private fun derivar(senha: String, salt: ByteArray, iteracoes: Int): ByteArray {
        val spec = PBEKeySpec(senha.toCharArray(), salt, iteracoes, TAMANHO_HASH * 8)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

/** Tokens opacos de sessão. No banco fica SÓ o hash SHA-256 do token. */
object Tokens {
    private const val TAMANHO_TOKEN = 32

    /** Token aleatório que vai para o cliente (cookie HttpOnly `fluxo_sessao`). */
    fun gerar(): String {
        val bytes = ByteArray(TAMANHO_TOKEN).also { SecureRandom().nextBytes(it) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Hash SHA-256 em hexadecimal — é isso que fica na tabela `sessoes`. */
    fun hash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

/**
 * Códigos de verificação de e-mail (6 dígitos). No banco fica SÓ o
 * hash — com salt por código (ver [hash]): sem salt, os 900 mil
 * valores possíveis permitem reverter qualquer código vivo offline
 * num vazamento do banco; com salt aleatório por código, cada código
 * exige o seu próprio dicionário.
 */
object Codigos {
    fun gerar(): String {
        // 6 dígitos, sem zero à esquerda (100000–999999).
        val n = 100_000 + SecureRandom().nextInt(900_000)
        return n.toString()
    }

    /** Salt aleatório por código (16 bytes, hexadecimal). */
    fun gerarSalt(): String {
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Hash do código: `SHA-256(salt + codigo)` quando há salt.
     * `salt == null` é o formato LEGADO (linhas gravadas antes da v6,
     * que ficam sem salt até expirarem — no máximo 10 min): só existe
     * para não invalidar códigos já emitidos na migração.
     */
    fun hash(codigo: String, salt: String?): String {
        val entrada = if (salt == null) codigo else salt + codigo
        val digest = MessageDigest.getInstance("SHA-256").digest(entrada.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Formato legado, sem salt — só para compatibilidade de testes. */
    fun hash(codigo: String): String = hash(codigo, null)
}

/** Validação de e-mail: sintaxe + existência do domínio (MX). */
object EmailUtil {
    private val emailRegex = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private const val TAMANHO_MAX_EMAIL = 160

    enum class DominioStatus { OK, SEM_MX, ERRO_DNS }

    /** Sintaxe e tamanho. Não toca na rede. */
    fun sintaxeValida(email: String): Boolean =
        email.length <= TAMANHO_MAX_EMAIL && emailRegex.matches(email.trim())

    /**
     * Checa o registro MX do domínio via DNS.
     * - OK: o domínio tem ao menos um MX.
     * - SEM_MX: o DNS respondeu, mas não há MX (domínio não recebe e-mail).
     * - ERRO_DNS: o DNS não respondeu / não foi possível consultar. NÃO é
     *   prova de que o domínio não existe, por isso o cadastro trata
     *   ERRO_DNS como "não foi possível verificar" e permite prosseguir
     *   (com aviso no log) em vez de bloquear o usuário.
     */
    fun verificarDominio(email: String): DominioStatus {
        val dominio = email.substringAfter("@", "")
        if (dominio.isBlank()) return DominioStatus.SEM_MX
        return try {
            val env = Hashtable<String, String>().apply {
                put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory")
                // Sem timeout explícito, um DNS que não responde deixaria
                // a thread presa até o timeout padrão da JVM.
                put("com.sun.jndi.dns.timeout.initial", "2000")
                put("com.sun.jndi.dns.timeout.retries", "2")
            }
            val ctx = InitialDirContext(env)
            try {
                val attrs = ctx.getAttributes("dns:$dominio", arrayOf("MX"))
                val mx = attrs.get("MX")
                if (mx != null && mx.size() > 0) DominioStatus.OK else DominioStatus.SEM_MX
            } finally {
                runCatching { ctx.close() }
            }
        } catch (e: Exception) {
            DominioStatus.ERRO_DNS
        }
    }
}

/**
 * Rate limiting DB-backed (migração v7): os contadores vivem na
 * tabela `limites_rate`, não em memória. Na Vercel cada instância
 * tinha o seu próprio mapa em memória — um atacante distribuía
 * requisições entre instâncias e contornava os limites, e restarts
 * zeravam tudo. No banco, qualquer instância vê o mesmo contador.
 *
 * O incremento é ATÔMICO entre instâncias: um único comando SQL
 * (upsert `ON CONFLICT DO UPDATE ... RETURNING` no Postgres e no
 * SQLite) cria a chave ou incrementa/reinicia a janela e devolve o
 * contador já atualizado. A versão anterior lia e gravava em passos
 * separados sob um `synchronized` que só valia dentro da JVM: duas
 * instâncias podiam tentar o INSERT da mesma chave nova ao mesmo
 * tempo (uma estourava a chave primária e virava 500) e incrementos
 * simultâneos se perdiam. O `synchronized(banco.trava)` continua só
 * para proteger a conexão única desta instância (JDBC não é
 * thread-safe), não como garantia entre instâncias.
 *
 * Exceção: o H2 dos testes (modo PostgreSQL) não suporta
 * `ON CONFLICT` nem `RETURNING`; nele cai para UPDATE atômico +
 * INSERT com retry em violação de unicidade. Produção (Postgres) e
 * desenvolvimento (SQLite) usam sempre o upsert atômico.
 *
 * A janela guardada é a da primeira gravação da chave: se a mesma
 * chave for usada com janelas diferentes, a expiração segue a janela
 * guardada até a janela virar. Na prática cada chave tem uma janela
 * fixa (auth, escrita, oauth), então isso não acontece.
 */
class LimitadorRate(private val banco: Banco) {
    /** Última varredura de expurgo (amortizada: no máximo 1 por minuto). */
    private val ultimaVarreduraMs = java.util.concurrent.atomic.AtomicLong(0)

    /** True só no H2 dos testes (sem ON CONFLICT/RETURNING). */
    private val ehH2: Boolean =
        (banco.config as? ConfigBanco.Postgres)?.jdbcUrl?.startsWith("jdbc:h2:") == true

    /**
     * Retorna true se a tentativa é permitida (e a registra) ou false se a
     * chave já estourou [maxTentativas] dentro de [janelaMs]. Chave nova
     * ou com a janela expirada recomeça do 1.
     */
    fun tentar(chave: String, maxTentativas: Int, janelaMs: Long): Boolean {
        val agora = System.currentTimeMillis()
        synchronized(banco.trava) {
            val ultimo = ultimaVarreduraMs.get()
            if (agora - ultimo >= 60_000 && ultimaVarreduraMs.compareAndSet(ultimo, agora)) {
                expurgarExpirados(agora)
            }
            val contador = incrementarAtomico(chave, agora, janelaMs)
            return contador <= maxTentativas
        }
    }

    /**
     * Cria a chave com contador 1 ou, se ela já existe, incrementa
     * (janela viva) / reinicia para 1 (janela expirada) — tudo num
     * comando só, devolvendo o contador resultante.
     */
    private fun incrementarAtomico(chave: String, agora: Long, janelaMs: Long): Int {
        if (ehH2) return incrementarH2(chave, agora, janelaMs)
        val sql = """
            INSERT INTO limites_rate (chave, contador, inicio_ms, janela_ms)
            VALUES (?, 1, ?, ?)
            ON CONFLICT (chave) DO UPDATE SET
                contador = CASE
                    WHEN ? - limites_rate.inicio_ms >= limites_rate.janela_ms THEN 1
                    ELSE limites_rate.contador + 1 END,
                inicio_ms = CASE
                    WHEN ? - limites_rate.inicio_ms >= limites_rate.janela_ms THEN ?
                    ELSE limites_rate.inicio_ms END,
                janela_ms = CASE
                    WHEN ? - limites_rate.inicio_ms >= limites_rate.janela_ms THEN ?
                    ELSE limites_rate.janela_ms END
            RETURNING contador
        """.trimIndent()
        // SQLite sob contenção entre processos pode devolver
        // "database is locked" mesmo com busy_timeout; retry curto
        // em vez de 500. No Postgres o upsert não precisa disto.
        var ultimaFalha: Exception? = null
        repeat(5) { tentativa ->
            try {
                banco.conexao.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, chave)
                    stmt.setLong(2, agora)
                    stmt.setLong(3, janelaMs)
                    stmt.setLong(4, agora)
                    stmt.setLong(5, agora)
                    stmt.setLong(6, agora)
                    stmt.setLong(7, agora)
                    stmt.setLong(8, janelaMs)
                    stmt.executeQuery().use { rs ->
                        check(rs.next()) { "upsert do rate limit não devolveu contador" }
                        return rs.getInt(1)
                    }
                }
            } catch (e: java.sql.SQLException) {
                if (!ehBancoOcupado(e)) throw e
                ultimaFalha = e
                Thread.sleep(10L * (tentativa + 1))
            }
        }
        throw ultimaFalha ?: IllegalStateException("rate limit indisponível")
    }

    /**
     * Fallback do H2 (só testes): UPDATE atômico; se a chave não
     * existe, INSERT; se outra instância inseriu no meio (violação
     * de unicidade), volta para o UPDATE em vez de estourar.
     */
    private fun incrementarH2(chave: String, agora: Long, janelaMs: Long): Int {
        repeat(5) {
            val atualizados = banco.conexao.prepareStatement(
                """
                UPDATE limites_rate SET
                    contador = CASE
                        WHEN ? - inicio_ms >= janela_ms THEN 1
                        ELSE contador + 1 END,
                    inicio_ms = CASE
                        WHEN ? - inicio_ms >= janela_ms THEN ?
                        ELSE inicio_ms END,
                    janela_ms = CASE
                        WHEN ? - inicio_ms >= janela_ms THEN ?
                        ELSE janela_ms END
                WHERE chave = ?
                """.trimIndent()
            ).use { stmt ->
                stmt.setLong(1, agora)
                stmt.setLong(2, agora)
                stmt.setLong(3, agora)
                stmt.setLong(4, agora)
                stmt.setLong(5, janelaMs)
                stmt.setString(6, chave)
                stmt.executeUpdate()
            }
            if (atualizados == 1) return lerContador(chave)
            try {
                banco.conexao.prepareStatement(
                    "INSERT INTO limites_rate (chave, contador, inicio_ms, janela_ms) VALUES (?, 1, ?, ?)"
                ).use { stmt ->
                    stmt.setString(1, chave)
                    stmt.setLong(2, agora)
                    stmt.setLong(3, janelaMs)
                    stmt.executeUpdate()
                }
                return 1
            } catch (e: java.sql.SQLException) {
                if (!ehViolacaoUnicidade(e)) throw e
                // Outra instância criou a chave: o próximo giro
                // incrementa pela via do UPDATE.
            }
        }
        throw IllegalStateException("rate limit indisponível")
    }

    private fun lerContador(chave: String): Int =
        banco.conexao.prepareStatement(
            "SELECT contador FROM limites_rate WHERE chave = ?"
        ).use { stmt ->
            stmt.setString(1, chave)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "contador do rate limit sumiu" }
                rs.getInt(1)
            }
        }

    private fun ehViolacaoUnicidade(e: java.sql.SQLException): Boolean =
        e.sqlState == "23505" || e.errorCode == 19 ||
            (e.message?.contains("unique", ignoreCase = true) == true)

    private fun ehBancoOcupado(e: java.sql.SQLException): Boolean =
        e.errorCode == 5 ||
            (e.message?.contains("database is locked", ignoreCase = true) == true) ||
            (e.message?.contains("busy", ignoreCase = true) == true)

    /** Remove as janelas cuja validade já passou. */
    fun expurgarExpirados(agoraMs: Long = System.currentTimeMillis()) {
        synchronized(banco.trava) {
            banco.conexao.prepareStatement(
                "DELETE FROM limites_rate WHERE inicio_ms + janela_ms <= ?"
            ).use { stmt ->
                stmt.setLong(1, agoraMs)
                stmt.executeUpdate()
            }
        }
    }
}

/**
 * Trabalho bloqueante fora do event loop: o Ktor/Netty atende as
 * requisições em poucas threads de evento — um PBKDF2 (~250–400 ms),
 * uma consulta DNS de MX (até ~6 s) ou um envio de e-mail prendia uma
 * delas e atrasava TODAS as outras requisições, inclusive o /health.
 * Esses trabalhos rodam em [Dispatchers.IO], que tem um pool próprio.
 */
suspend fun <T> emIO(bloco: suspend () -> T): T =
    withContext(Dispatchers.IO) { bloco() }

/** Hash PBKDF2 no dispatcher IO. */
suspend fun hashSenhaEmIO(senha: String): String = emIO { Senhas.hash(senha) }

/** Verificação PBKDF2 no dispatcher IO. */
suspend fun verificarSenhaEmIO(senha: String, hash: String): Boolean =
    emIO { Senhas.verificar(senha, hash) }

/** Hash falso de equalização de tempo no dispatcher IO. */
suspend fun hashFalsoEmIO(senha: String) = emIO { Senhas.hashFalso(senha) }

/** Consulta DNS de MX no dispatcher IO. */
suspend fun verificarDominioEmIO(email: String): EmailUtil.DominioStatus =
    emIO { EmailUtil.verificarDominio(email) }
