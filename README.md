# Fluxo — Quadro Kanban

**Fluxo** é um quadro Kanban real e funcional: crie quadros, organize o
trabalho em colunas e cartões, arraste cartões entre colunas e acompanhe
prazos e prioridades.

O projeto nasceu de uma engenharia reversa do conceito de Kanban
(cartões e colunas para controlar fluxos de trabalho), com o estudo de
caso de um consultório médico — e foi reconstruído do zero como produto,
não como exercício de aula.

> **Login (v4):** o app exige conta — Google ou e-mail + senha com
> código de verificação. Todas as rotas `/api/*` (exceto `/health` e
> `/api/auth/*`) exigem o cookie de sessão HttpOnly `fluxo_sessao` e
> só enxergam os quadros da conta logada. O app começa vazio, pronto
> para uso real: não há cartões nem quadros de demonstração.
>
> **Adoção de quadros antigos:** quadros criados antes do login não
> têm dono (`usuario_id` NULL) e são adotados pela primeira conta que
> fizer login depois da migração. É um app de um usuário só — a
> adoção acontece uma única vez, na primeira sessão criada.

### Demonstração pública (sem login)

Na tela de login há o botão **“Ver demonstração — entrar sem login”**: ele abre um quadro Consultório Médico de exemplo direto no navegador, sem conta, sem código e sem nenhuma API. Os dados da demonstração ficam só no navegador do visitante (localStorage `fluxo-demo-v1`) e nada é enviado ao servidor — o backend não muda nem é chamado em demonstração.

## Banco de dados: SQLite local ou Postgres na nuvem

O Fluxo escolhe o banco pelo ambiente, sem mudar nada no código:

| Ambiente | Banco | Como |
| --- | --- | --- |
| Local (sem `DATABASE_URL`) | SQLite | Arquivo `./fluxo.db` (ou `DB_PATH`) |
| Vercel (`DATABASE_URL` definida) | Postgres (Neon) | URL `postgres://...` convertida para JDBC |

Na Vercel o disco é efêmero — o SQLite local **não persiste** lá
(cada instância teria seu próprio banco vazio). Por isso, na Vercel,
`DATABASE_URL` é obrigatória para os dados sobreviverem: sem ela o
app até sobe, mas perde tudo ao reiniciar. Localmente, sem
`DATABASE_URL`, continua tudo igual a antes (SQLite).

## Funcionalidades

- **Login:** Google (OAuth2, authorization code flow com `state`
  anti-CSRF em cookie HttpOnly e guardado no banco, só o hash —
  funciona mesmo quando o /google e o callback caem em instâncias
  diferentes) ou e-mail + senha com verificação por
  código de 6 dígitos (Resend). Criar conta, esqueci a senha
  (redefinição por código) e sair — tudo na tela de login, no mesmo
  desenho do app. O rodapé da tela de login tem os links
  **Privacidade** (`/privacidade`) e **Termos** (`/termos`) — páginas
  públicas, no mesmo desenho do app, exigidas pela tela de
  consentimento OAuth do Google. O arquivo de verificação do Google
  Search Console (`/googlea68731363b5e2388.html`, público, sem login)
  prova a propriedade do domínio — não remover. O perfil no rodapé da sidebar mostra o nome real
  da sessão (do Google ou informado no cadastro; sem nome, usa o
  prefixo do e-mail) com as iniciais no avatar — nunca um nome fixo.
  O menu do perfil (chevron) mostra o e-mail da sessão e o Sair.
  Senhas em PBKDF2-HMAC-SHA256 com 600.000 iterações (hashes com menos
  de 100.000 iterações são recusados); sessões só com hash SHA-256 do
  token (7 dias); códigos só com hash SHA-256(salt + código), salt
  aleatório por código (10 min, máx. 5 tentativas, reenvio após 60 s,
  consumo atômico — o segundo uso paralelo do mesmo código falha).
  Bloqueio progressivo de login: 5/10/20 falhas → 5/15/60 min por
  e-mail (DB-backed; o login com Google continua funcionando como
  saída — o bloqueio por e-mail permite travar a conta alheia).
  Trocar a senha (painel Configurações) revoga todas as sessões;
  "Encerrar outras sessões" revoga todas exceto a atual. Rate limit:
  10 tentativas por IP+e-mail em 15 min + agregado 200/IP/15 min nas
  rotas de auth (o callback do Google também é limitado) e 300/usuário
  + 200/IP em 15 min nas rotas de escrita (GETs não são limitados).
  Headers de segurança (CSP, nosniff, DENY, no-referrer,
  Permissions-Policy) em todas as respostas — o HSTS vem do edge da
  Vercel, não do app. Anexos têm o tipo derivado por magic bytes
  (allowlist) e o download serve `application/octet-stream` fora dela.
  Sem as credenciais do Google, o botão fica desabilitado
  (`/api/auth/google` → 501); sem a chave do Resend, `email: false`
  e as rotas que precisam enviar retornam 502. O código de
  verificação nunca vai para o log.
- **Quadros:** criar, renomear, duplicar, arquivar/restaurar, excluir,
  trocar a cor de fundo (cores prontas ou personalizada com o seletor
  de cor), listar. Quadros arquivados ficam fora do seletor e podem
  ser restaurados ou excluídos definitivamente na visão Arquivados.
- **Colunas:** criar, renomear, excluir, reordenar (menu da coluna).
- **Cartões:** criar, editar (título, descrição, prioridade, data
  limite), mover entre colunas e reordenar por arrastar e soltar, excluir.
  O menu `⋮` de cada cartão abre os detalhes ou exclui o cartão.
- **Gerenciamento de tarefas:** o modal de detalhe do cartão tem
  descrição, prazo, prioridade, **subtarefas** (checklist com
  progresso `✓ x/y` no cartão e na lista), **comentários** e
  **anexos** (guardados no banco — a Vercel não tem disco — máx.
  5 MB por arquivo e 10 por cartão). O selo de prazo mostra
  "Hoje", "Amanhã", "Em X dias" ou "Atrasado há X dias".
- **Modelos na criação do quadro** (só colunas, sem cartões falsos):
  - **Quadro em branco** — A fazer / Em andamento / Concluído.
  - **Consultório Médico** — Agendado / Triagem / Em consulta /
    Concluído / Cancelado.
- **Layout (redesign):** sidebar com Quadros, Arquivados e
  Configurações (tema claro/escuro persistido e perfil da sessão),
  navbar com busca global, sino de notificações e criação rápida,
  barra do quadro com seletor (a última opção, "＋ Novo quadro",
  abre a criação), cores, Compartilhar (copiar link com
  `?quadro=id`) e menu Mais (novo quadro, renomear, arquivar,
  duplicar, excluir). O botão "＋ Adicionar outra" cria uma lista.
  Colunas com contador circular de cartões e menu `⋯` (renomear,
  mover, excluir).
- **Busca global:** filtra em tempo real por título, descrição,
  prioridade e prazo do cartão, e sugere quadros pelo nome (clicar
  abre o quadro). Não altera nem exclui dados — limpar a busca
  restaura tudo.
- **Notificações:** o sino lista cartões atrasados e vencendo hoje
  (de todos os quadros), com a contagem de não lidas; abrir o painel
  marca como lido. Clicar numa notificação abre o quadro e o cartão.
- **Visualizações:** Kanban ou lista (mesmos dados; na lista, título,
  prioridade e prazo), alternância no canto inferior direito, junto
  com o botão de tela cheia.
- **Interface:** fundo marmorizado laranja, painéis em vidro escuro
  (tema escuro, padrão) ou vidro claro (tema claro), colunas com
  contador de cartões, cartões claros com etiquetas de prioridade
  (alta, média, baixa), estados vazios, toasts de confirmação/erro
  com fechamento manual, responsiva (sidebar recolhível no celular).

## Como rodar localmente

### Com Gradle (recomendado)

```bash
gradle run
# abre http://localhost:8080
```

O banco é criado em `./fluxo.db` (SQLite). Para outro caminho:

```bash
DB_PATH=./meu-banco.db gradle run
```

Para rodar localmente contra Postgres (ex.: um Neon de testes),
basta definir `DATABASE_URL` — o resto é igual:

```bash
DATABASE_URL=postgres://usuario:senha@host:5432/neondb?sslmode=require gradle run
```

### Com Docker

```bash
docker build -t fluxo .
docker run -p 8080:8080 fluxo
# com banco externo:
docker run -p 8080:8080 -e DATABASE_URL=postgres://usuario:senha@host:5432/neondb?sslmode=require fluxo
```

> O build da imagem Docker **não foi validado nesta VM** (sem Docker
> disponível) — validar na máquina/CI antes do primeiro deploy.

### Variáveis de ambiente

| Variável | Padrão | Descrição |
| --- | --- | --- |
| `DATABASE_URL` | — | URL do Postgres (`postgres://...`, formato do Neon). Quando definida, manda sobre o SQLite. Obrigatória na Vercel. |
| `PORT` | `8080` | Porta do servidor (a Vercel injeta `PORT`, padrão 80) |
| `DB_PATH` | `fluxo.db` | Caminho do banco SQLite (só quando não há `DATABASE_URL`) |
| `APP_BASE_URL` | — | URL pública do app (ex.: `https://fluxo-elisonaraujos-projects.vercel.app`). Obrigatória só quando o Google está configurado (fail-fast no boot sem ela, para o redirect do OAuth sair certo); sem Google, é opcional. Local: `http://localhost:8080` (o callback local usa essa URL). |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | — | Credenciais OAuth do Google Cloud (console.cloud.google.com/apis/credentials). Sem elas, o login com Google fica desabilitado (501). Redirect URI: `<APP_BASE_URL>/api/auth/google/callback`. |
| `RESEND_API_KEY` | — | Chave da API do Resend (envio dos códigos por e-mail). Sem ela, `email: false` e as rotas que precisam enviar retornam 502. |
| `RESEND_FROM` | `Fluxo <onboarding@resend.dev>` | Remetente dos e-mails de código. Sem domínio verificado no Resend, o remetente padrão só envia para o e-mail da própria conta Resend. |

> Nunca colar segredos no chat nem no repositório — as chaves vão em
> variáveis de ambiente (na Vercel: Settings → Environment Variables).

## Deploy na Vercel

O Fluxo roda na Vercel como container (Container preset): a Vercel
detecta o `Dockerfile` na raiz do repo, constrói a imagem e serve o
app como Function. O servidor escuta em `$PORT` e o banco é o Neon
(Postgres) via `DATABASE_URL`.

### Passo a passo

1. **Criar a conta na Vercel** (login com GitHub) em
   [vercel.com](https://vercel.com).
2. **Criar o banco no Neon** (2 jeitos — só um):
   - **Pela Vercel (recomendado):** no projeto, abrir a aba
     **Storage** (ou o Marketplace) → **Neon** → criar o banco. A
     integração injeta `DATABASE_URL` (e `DATABASE_URL_UNPOOLED`)
     automaticamente nas variáveis do projeto.
   - **No console do Neon** ([neon.tech](https://neon.tech)): criar
     o projeto e copiar a connection string
     (`postgres://usuario:senha@host:5432/neondb?sslmode=require`).
3. **Importar o repositório** `elisondsaraujo/fluxo` na Vercel
   (Add New → Project → Import Git Repository). O preset
   **Container** é detectado sozinho pelo `Dockerfile` — não mudar.
4. **Conferir as variáveis** em Settings → Environment Variables:
   `DATABASE_URL` deve estar lá (injetada pela integração do Neon,
   ou colada manualmente se o banco foi criado fora da Vercel).
   Sem ela, o app usa SQLite efêmero e perde os dados. Para o
   login funcionar de verdade, acrescentar também
   `GOOGLE_CLIENT_ID` e `GOOGLE_CLIENT_SECRET` (cliente OAuth
   criado no Google Cloud, com o redirect
   `https://<projeto>.vercel.app/api/auth/google/callback`) e
   `RESEND_API_KEY` (chave do Resend, para o envio dos códigos por
   e-mail) — e `APP_BASE_URL` com a URL pública do app. Sem essas
   variáveis, o login com Google fica desabilitado e o e-mail não
   envia código (o app sobe normalmente, só com o login limitado).
5. **Deploy** e abrir `https://<projeto>.vercel.app/health` — tem
   que responder `{"status":"ok"}`.

### Limites do plano gratuito (Hobby, verificado em 2026-12-06)

- **Vercel Hobby:** 4 h de CPU ativa, 360 GB-hora de memória
  provisionada e 1 milhão de invocações por mês; sem tráfego por
  5 min a instância desliga — a primeira requisição depois disso
  demora alguns segundos (cold start da JVM).
- **Neon gratuito:** ~0,5–1 GB de armazenamento, ~100 h de
  computação por mês, 1 projeto; o banco pausa após 5 min sem uso
  e acorda na primeira conexão (alguns segundos).

## API

Base: `http://localhost:8080/api`. Todas as respostas são JSON.
Erros devolvem `{"erro": "..."}` com 400 (entrada inválida) ou 404
(recurso não encontrado). **Todas as rotas `/api/*`, exceto
`/health` e `/api/auth/*`, exigem o cookie de sessão HttpOnly
`fluxo_sessao`** (o header `Authorization: Bearer` não é mais
aceito) e só enxergam os dados da conta logada — sem cookie, 401;
recurso de outra conta, 404. Escritas (`POST`/`PUT`/`PATCH`/`DELETE`)
com `Origin` de outro site dão 403 (CSRF).

### Autenticação (`/api/auth/*`)

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/api/auth/config` | `{"google": bool, "email": bool}` conforme as variáveis |
| `POST` | `/api/auth/registrar` | Cria a conta: `{email, senha, nome?}` — responde **sempre 201** genérico, sem revelar se o e-mail já existe. O nome é opcional; vazio, usa o prefixo do e-mail. |
| `POST` | `/api/auth/verificar` | Confirma o código: `{email, codigo}` → `{usuario}` + cookie de sessão HttpOnly |
| `POST` | `/api/auth/login` | `{email, senha}` — só com e-mail verificado; login de não-verificada **não** reenvia código (403 orientando o botão de reenvio); responde `{usuario}` + cookie de sessão HttpOnly |
| `POST` | `/api/auth/reenviar-codigo` | Reenvia o código: `{email}` — intervalo mínimo de 60 s (429 antes disso) |
| `POST` | `/api/auth/logout` | Revoga a sessão atual e limpa o cookie |
| `POST` | `/api/auth/trocar-senha` | `{senhaAtual, novaSenha}` — exige a senha atual; revoga TODAS as sessões, inclusive a atual (o frontend volta ao login). Contas Google (sem senha) → 400. |
| `POST` | `/api/auth/revogar-todas` | Revoga todas as sessões exceto a atual ("encerrar outras sessões"). |
| `GET` | `/api/auth/eu` | `{id, email, nome, provider, emailVerificado}` da sessão |
| `POST` | `/api/auth/esqueci-senha` | `{email}` — sempre 200 genérico (não revela se a conta existe) |
| `POST` | `/api/auth/redefinir-senha` | `{email, codigo, novaSenha}` — reusa `codigos_verificacao` (um código por e-mail: redefinir invalida o código de cadastro e vice-versa) e marca o e-mail como verificado; revoga todas as sessões |
| `GET` | `/api/auth/google` | Inicia o OAuth do Google (redirect; sem credenciais → 501) |
| `GET` | `/api/auth/google/callback` | Callback do Google — emite a sessão em cookie HttpOnly e devolve o app (`/`). Vinculação estrita: e-mail com outro provider, ou mesmo provider com outro `sub`, dá conflito (nada criado/vinculado, nenhuma sessão). |

### Quadros, colunas, cartões e tarefas

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/health` | `{"status":"ok"}` (com ping no banco) |
| `GET` | `/privacidade` | Política de Privacidade (pública, sem login — link exigido na tela de consentimento OAuth do Google) |
| `GET` | `/termos` | Termos de Serviço (pública, sem login — link exigido na tela de consentimento OAuth do Google) |
| `GET` | `/googlea68731363b5e2388.html` | Arquivo de verificação do Google Search Console (público, sem login — conteúdo exato do arquivo baixado no Console; não remover) |
| `GET` | `/api/quadros` | Lista quadros ativos com total de cartões |
| `GET` | `/api/quadros/arquivados` | Lista quadros arquivados |
| `POST` | `/api/quadros` | Cria quadro: `{nome, modelo: "branco" \| "consultorio", cor?}` |
| `GET` | `/api/quadros/{id}` | Quadro completo (colunas + cartões) |
| `PUT` | `/api/quadros/{id}` | Renomeia / troca a cor / arquiva: `{nome?, cor?, arquivado?}` |
| `POST` | `/api/quadros/{id}/duplicar` | Cópia com colunas e cartões (`"<nome> (cópia)"`) |
| `DELETE` | `/api/quadros/{id}` | Exclui o quadro (cascata) |
| `POST` | `/api/quadros/{id}/colunas` | Cria coluna: `{nome}` |
| `PUT` | `/api/colunas/{id}` | Renomeia / reordena: `{nome?, posicao?}` |
| `DELETE` | `/api/colunas/{id}` | Exclui a coluna (cascata) |
| `POST` | `/api/colunas/{id}/cartoes` | Cria cartão: `{titulo, descricao?, prioridade?, dataLimite?}` |
| `GET` | `/api/cartoes/{id}` | Detalhe do cartão (subtarefas, comentários, anexos) |
| `PUT` | `/api/cartoes/{id}` | Edita: `{titulo?, descricao?, prioridade?, dataLimite?, removerDataLimite?}` |
| `DELETE` | `/api/cartoes/{id}` | Exclui o cartão |
| `PUT` | `/api/cartoes/{id}/mover` | Move: `{colunaId, posicao}` |
| `GET` | `/api/cartoes/{id}/subtarefas` | Lista subtarefas do cartão |
| `POST` | `/api/cartoes/{id}/subtarefas` | Cria subtarefa: `{titulo}` |
| `PUT` | `/api/subtarefas/{id}` | Renomeia / reordena: `{titulo?, concluida?, posicao?}` |
| `PUT` | `/api/subtarefas/{id}/alternar` | Inverte concluída |
| `DELETE` | `/api/subtarefas/{id}` | Exclui a subtarefa |
| `GET` | `/api/cartoes/{id}/comentarios` | Lista comentários do cartão |
| `POST` | `/api/cartoes/{id}/comentarios` | Cria comentário: `{texto}` |
| `DELETE` | `/api/comentarios/{id}` | Exclui o comentário |
| `GET` | `/api/cartoes/{id}/anexos` | Lista anexos do cartão (só metadados) |
| `POST` | `/api/cartoes/{id}/anexos` | Upload multipart (campo `arquivo`, máx. 5 MB → 413; máx. 10 por cartão) |
| `GET` | `/api/anexos/{id}` | Abre o anexo (`inline` para imagem/PDF, `attachment` para o resto) |
| `DELETE` | `/api/anexos/{id}` | Exclui o anexo |

Prioridade: `baixa`, `media` ou `alta`. Data limite: `AAAA-MM-DD`.
Cor: hexadecimal `#RRGGBB`. O cartão na listagem traz o progresso
do checklist (`subtarefasTotal` / `subtarefasConcluidas`).

## Estrutura

```
fluxo/
├── build.gradle.kts            # Kotlin 2.4.21, Ktor 3.6.1, SQLite 3.54.1.0, Postgres 42.7.4
├── settings.gradle.kts
├── Dockerfile                  # deploy (Vercel, Container preset)
├── src/main/kotlin/com/fluxo/
│   ├── Application.kt          # main + configuração do Ktor
│   ├── Autenticacao.kt         # senhas (PBKDF2), tokens, códigos, e-mail (MX), rate limit
│   ├── Database.kt             # SQLite local ou Postgres (DATABASE_URL) + migrações v1–v5
│   ├── EmailFluxo.kt           # envio de códigos via Resend
│   ├── GoogleOAuth.kt          # OAuth2 do Google (code flow + userinfo)
│   ├── HttpFluxo.kt            # cliente HTTP (token do Google, Resend)
│   ├── Modelos.kt              # DTOs, modelos de quadro, validação
│   ├── Repositorio.kt          # CRUD de quadros, colunas e cartões
│   ├── RepositorioAuth.kt      # usuários, sessões, códigos, adoção de órfãos
│   ├── Rotas.kt                # API REST (com guarda de auth por rota)
│   └── RotasAuth.kt            # rotas /api/auth/*
├── src/main/resources/static/
│   └── index.html              # frontend (arquivo único, sem build)
└── src/test/kotlin/com/fluxo/
    ├── FluxoTest.kt            # 77 testes (JUnit 5, SQLite)
    └── FluxoPostgresTest.kt    # testes no dialeto Postgres via H2
```

## Testes

```bash
gradle test
```

> `./gradlew` **não existe** neste repositório (sem wrapper, igual ao
> Vendi) e o `gradle test` precisa rodar numa máquina com Gradle ou no
> CI antes de considerar um deploy validado — nesta VM a verificação
> usa `kotlinc` + JUnit Console (ver `~/workspace/fluxo-scripts/`).

Verificação local feita aqui: **105/105 testes** (SQLite + Postgres via
H2 em modo PostgreSQL), **e2e 176/176** no SQLite (servidor no ar, auth
completa com código carimbado no banco de teste, isolamento por
usuário, tarefas com subtarefas/comentários/anexos, arquivamento e
duplicação, persistência após reiniciar, páginas legais públicas,
headers de segurança, bloqueio progressivo de login, trocar-senha e
revogar-todas, consumo atômico do código, rate limit de escrita e do
callback, anexos por magic bytes) + **e2e 43/43** no caminho
Postgres (servidor com `DATABASE_URL` apontando para o H2 em modo
PostgreSQL) + **teste de frontend 32/32** em jsdom (páginas legais e
rodapé do login com os links, tema, app escondido e a UI de trocar
senha/encerrar outras sessões — `~/workspace/fluxo-scripts/fluxo-domtest/`).

> Não verificado localmente: o fluxo real do Google e do Resend (sem
> credenciais nesta VM), a conexão real com o Neon (o caminho
> Postgres foi validado contra o H2 em modo PostgreSQL — o carimbo
> do código no e2e Postgres para o servidor e volta a subir, porque
> o AUTO_SERVER do H2 não aceita conexão TCP nesta VM) e o deploy
> real na Vercel (sem Docker nesta VM). Rodar o `gradle test` na
> máquina/CI antes do merge.

## Próximos passos (v2)

- Membros e atribuição de cartões (o Compartilhar hoje só copia o
  link — não há convites nem permissões, porque o app é de uso
  individual com uma conta só).
- Arquivar cartões em vez de excluir.
- Lembretes com data/hora (hoje o sino só cobre prazo vencido/hoje).

## Pendências de segurança (para decisão — não entram nesta rodada)

Auditoria de 2026-12-07 (branch `muse-fluxo-seguranca-2026-12-07`):

- **MFA/2FA, captcha e WAF** — não implementados; aguardam decisão.
- **Token em cookie HttpOnly** — feito na revisão lote 3 (2026-12-07):
  a sessão vive no cookie HttpOnly `fluxo_sessao` (`SameSite=Lax`,
  `Secure` só em HTTPS, 7 dias); o corpo da resposta não traz mais o
  token, o `Authorization: Bearer` não é aceito e as escritas exigem
  `Origin` própria (CSRF).
- **Paginação/N+1** — débito conhecido, não corrigido.
- **Rate limit distribuído** — o `RateLimit` é em memória: zera no
  restart e não vale entre instâncias (na Vercel, cada container tem
  o seu). Migrar para Redis/Postgres quando o volume justificar.
- **pgjdbc 42.7.15** — o bump desta rodada foi para 42.7.12 (corrige
  CVE-2025-49146, CVE-2026-42198 e CVE-2026-54291); a 42.7.15 corrige
  mais CVEs (CVE-2026-134841–134848, CVE-2026-107313, CVE-2026-107315)
  e pode ser o próximo bump.
- **Ktor 3.6.2** — sem urgência; a versão 3.6.1 continua.
