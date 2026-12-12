package com.fluxo

/**
 * Headers de segurança, enviados em TODAS as respostas do Ktor —
 * incluindo o `index.html` estático, as páginas legais, as rotas da
 * API, os erros do StatusPages e os redirects do OAuth — pelo
 * interceptor instalado em [configureApp] (fase Call, antes do
 * roteamento). Mesmo desenho do app irmão Vendi.
 *
 * Content-Security-Policy — o frontend é um arquivo só com `<script>`
 * e `<style>` inline, então a CSP precisa permitir exatamente isso, e
 * nada além:
 * - `script-src 'self' 'unsafe-inline'`: os scripts inline do
 *   `index.html` (não há scripts externos). O `unsafe-inline` é o
 *   preço de manter o frontend num arquivo só; sem ele, o app quebra.
 * - `style-src 'self' 'unsafe-inline'`: o CSS inline do `index.html`.
 * - `img-src 'self' data: https://images.unsplash.com https://i.postimg.cc`:
 *   só imagens da própria origem, `data:` URIs e desses dois hosts. O
 *   `data:` é obrigatório: o fundo da tela de login e da inicial é a
 *   foto de bolhas embutida na página como `data:image/jpeg;base64`
 *   (desde a main 499eb9d) e o navegador só pinta um `background-image`
 *   em `data:` quando o esquema está listado no `img-src` — sem ele,
 *   a foto é bloqueada pela CSP e só aparece o gradiente de fallback
 *   (foi o que aconteceu em 2026-12-07/08: o HTML tinha a foto, byte
  *   a byte certa, mas nenhum navegador a mostrava). `data:` no
   *   `img-src` é de baixo risco: imagem não executa código. O mármore
    *   das páginas legais (`photo-1611464763511`) continua no Unsplash;
     *   o Postimages fica listado por compatibilidade (não é mais
      *   referenciado desde o embutimento). Nenhum outro host externo de
       *   imagem é permitido.
 * - `connect-src 'self'`: o frontend só chama a própria API.
 * - `font-src 'self'`: só a fonte do sistema, nenhuma webfont.
 * - `object-src 'none'`, `base-uri 'self'`, `form-action 'self'`,
 *   `frame-ancestors 'none'`: o app não usa plugins, não injeta
 *   `<base>`, só envia formulários para si mesmo e nunca pode ser
 *   embutido num `<iframe>` (anti-clickjacking, junto com o
 *   `X-Frame-Options: DENY`).
 * - `default-src 'self'`: o resto (áudio, vídeo, workers...) só da
 *   própria origem — o service worker do PWA (`/sw.js`) e o
 *   `manifest.json` são da própria origem e caem aqui (o script do
 *   worker também passa por `script-src 'self'`).
 *
 * HSTS NÃO está aqui de propósito: o edge da Vercel já injeta
 * `Strict-Transport-Security: max-age=63072000; includeSubDomains;
 * preload` em produção (verificado por curl em 2026-12-07) — enviar
 * de novo duplicaria o header. Sobre HTTP (desenvolvimento local) o
 * HSTS é ignorado pelo navegador de qualquer forma.
 *
 * Referrer-Policy `no-referrer`: o app não tem nenhum uso legítimo do
 * Referer — não há links externos nem analytics. O token de sessão
 * vive no hash da URL (`/#token=...`, que nunca é enviado no Referer),
 * mas zerar o Referer elimina qualquer vazamento de detalhe da URL sem
 * custo.
 *
 * Permissions-Policy: o app não usa câmera, microfone nem
 * geolocalização — tudo negado.
 */
fun cabecalhosSeguranca(): Map<String, String> = mapOf(
    "Content-Security-Policy" to diretivasCsp(),
    "X-Content-Type-Options" to "nosniff",
    "X-Frame-Options" to "DENY",
    "Referrer-Policy" to "no-referrer",
    "Permissions-Policy" to "camera=(), microphone=(), geolocation=()"
)

/** A CSP, como uma string só (os testes conferem diretiva por diretiva). */
fun diretivasCsp(): String = listOf(
    "default-src 'self'",
    "script-src 'self' 'unsafe-inline'",
    "style-src 'self' 'unsafe-inline'",
    "img-src 'self' data: https://images.unsplash.com https://i.postimg.cc",
    "connect-src 'self'",
    "font-src 'self'",
    "object-src 'none'",
    "base-uri 'self'",
    "form-action 'self'",
    "frame-ancestors 'none'"
).joinToString("; ")
