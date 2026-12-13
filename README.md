# Fluxo — Quadro Kanban

**Fluxo** é um quadro Kanban real e funcional: crie quadros, organize o
trabalho em colunas e cartões, arraste cartões entre colunas e acompanhe
prazos e prioridades.

O projeto nasceu de uma engenharia do conceito de Kanban
(cartões e colunas para controlar fluxos de trabalho), com o estudo de
caso de um consultório médico — e foi reconstruído do zero como produto,
não como exercício de aula.

> **Login:** o app exige conta — Google ou e-mail + senha com
> código de verificação. As rotas de dados `/api/*` e as rotas de
> conta (`/api/auth/eu`, trocar senha, encerrar sessões e excluir
> conta) exigem o cookie de sessão HttpOnly `fluxo_sessao` e só
> enxergam os quadros da conta logada. Uma conta nova começa sem
> quadros — mas a tela vazia oferece criar o quadro modelo
> Consultório Médico em um clique, para o app depois do login não
> ser só uma tela vazia (primeira experiência guiada, Fase 1).
>
> **Adoção de quadros antigos:** quadros criados antes do login não
> têm dono (`usuario_id` NULL) e só são adotados quando existe um
> único usuário no sistema — o cenário legado de um usuário só,
> verificado a cada login/verificação enquanto houver um único
> usuário. Com vários usuários, quadros órfãos não
> são entregues a quem logar primeiro: ficam sem dono até uma
> decisão manual.

### Demonstração pública (sem login)

Na tela de login há o botão **“Ver demonstração”**: ele abre um quadro Consultório Médico de exemplo direto no navegador, sem conta e sem código. Depois de aberta, as ações da demonstração não chamam `/api/*`: os dados ficam só no navegador do visitante (localStorage `fluxo-demo-v1`) e nada é enviado ao servidor. (O carregamento inicial da página, antes do clique, consulta `/api/auth/config` e tenta `/api/auth/eu`.)

## Visão do produto

**fluxo. — Work moves better.** Plataforma de organização e
gerenciamento de fluxos de trabalho: Kanban, tarefas e
acompanhamento (colaboração entre contas é a Fase 4; hoje as
contas são isoladas e o Compartilhar só copia o link). O objetivo
não é ser só um projeto funcional de portfólio, e sim um produto com acabamento de SaaS profissional —
tudo funcionando de verdade, sem botão decorativo, dado falso ou
fluxo incompleto — com identidade própria, sem copiar Trello, Notion
ou Jira. Um recrutador, engenheiro ou gestor abre o produto e
percebe que quem construiu sabe fazer software, entende engenharia
de produto e se preocupa com o pós-produção.

## Roadmap — as 5 fases

A demonstração existe e a Fase 1 foi concluída (frontend separado em `fluxo.css`/`fluxo.js`, CI, Docker e testes de regressão, primeira experiência guiada). As fases seguintes são o plano, nesta ordem:

| Fase | Nome | Escopo |
| --- | --- | --- |
| 1 | Fundação e qualidade | Organizar o frontend sem quebrar funcionalidades, revisar a arquitetura Kotlin, corrigir inconsistências entre documentação e código, CI/CD, Docker/deploy e testes de regressão. Primeira experiência guiada para conta nova não começar numa tela vazia. |
| 2 | Experiência premium | Redesign completo, dashboard, onboarding, animações discretas (150–250 ms), acessibilidade e responsividade real em celular, tablet e desktop. |
| 3 | Segurança e confiabilidade | MFA/2FA, backup e recuperação do PostgreSQL, monitoramento de erros e auditoria de operações. (Rate limit distribuído no banco: feito.) |
| 4 | Recursos empresariais | Equipes (contas individuais isoladas já existem) e convites por e-mail, permissões por quadro, atribuição de responsáveis, histórico e notificações persistentes. Exige mudança real no modelo de dados e na autorização do backend. |
| 5 | Apresentação comercial | Demonstração interativa, documentação técnica, página institucional, capturas reais do produto e apresentação de arquitetura e segurança. |

## Arquitetura e evolução

| Área | Situação identificada | Evolução |
| --- | --- | --- |
| Frontend | HTML, CSS e JS concentrados em `index.html` | Separado em `index.html` + `fluxo.css` + `fluxo.js` (Fase 1, concluído) |
| Backend | Kotlin + Ktor | Manter e fortalecer — sem reescrever nem trocar de linguagem |
| Banco | SQLite / PostgreSQL | Melhorar consultas e escalabilidade |
| Autenticação | Google e e-mail com código de 6 dígitos | MFA e gestão de dispositivos (Fase 3) |
| Segurança | Headers, sessão HttpOnly e rate limit | Rate limit atômico no banco (lote 2 + upsert em 2026-12-12); auditoria (Fase 3) |
| Testes | Unitários e E2E | CI no GitHub Actions (ver “Testes” para a última verificação datada) |
| Demonstração | Dados isolados no navegador; ações sem chamadas a `/api/*` depois de aberta | Experiência guiada e mais completa |
| Compartilhamento | Apenas cópia de link | Compartilhamento real com permissões (Fase 4) |

### CSS mobile-first

A folha de estilos (`src/main/resources/static/fluxo.css`) é
**mobile-first**: a base descreve o celular — tela estreita, uma
coluna, só o conteúdo essencial e alvos de toque de pelo menos
44px — e cada breakpoint de largura mínima **acrescenta** o que a
tela maior permite, nunca o contrário. Os pontos de virada foram
escolhidos pelo conteúdo (onde o quadro começa a ficar apertado ou
largo demais), não por modelo de aparelho:

| Faixa | O que muda |
| --- | --- |
| Base (até 480px) | Celular: drawer sobreposto, coluna do quadro em ~84vw com espiada da próxima, escala de app móvel, modais quase em tela cheia |
| `min-width: 481px` | Celular grande / tablet pequeno: coluna com largura fixa maior |
| `min-width: 769px` | Tablet e notebook pequeno: escala de desktop, barra do quadro em uma linha, busca larga |
| `min-width: 1025px` | Desktop: sidebar fixa ao lado do quadro |

As exceções com limite superior são as de paisagem até 1024px
(inclusive celular deitado com altura até 500px, onde a altura
manda) e `prefers-reduced-motion`. A refatoração para esta ordem
não mudou o visual em nenhuma largura: os valores computados foram
conferidos por script contra a folha anterior em 360/390/430/768/
1024/1280/1440/1920px.

## Problema conhecido do login

Ao criar conta, a tela pede um código de 6 dígitos que pode não
chegar. A causa conhecida é o envio por e-mail (Resend): sem chave
configurada o código nunca é enviado; com chave e sem domínio
verificado, o remetente padrão só entrega para o e-mail da própria
conta Resend — outros destinatários não recebem. A tela de
verificação usa texto neutro, sem afirmar que o código foi enviado,
e o botão **Reenviar código** mostra uma falha genérica quando o
envio falha. Por isso a demonstração existe: ninguém fica preso na
tela de login para conhecer o projeto. Para corrigir de vez, é
preciso verificar um domínio próprio no Resend e configurar
`RESEND_FROM` com um endereço desse domínio (ver "Variáveis de
ambiente").

## O que o produto precisa ter por dentro

O app real, depois do login, não pode ser uma tela vazia. O padrão é
o das referências SaaS que inspiram o Fluxo: tudo funcionando, cada
botão com efeito real. Parte da lista já existe (paginação,
notificações de prazo, arquivamento com recuperação, acessibilidade
de teclado/foco); ela descreve o alvo completo.

- **Experiência:** dashboard com resumo, indicadores de
  concluídas/pendentes/atrasadas, filtros por prioridade/prazo/
  coluna, histórico por cartão, desfazer, atalhos de teclado,
  salvamento com feedback, confirmação em ações destrutivas,
  onboarding e acessibilidade.
- **Gestão de trabalho:** membros e convites, responsáveis,
  permissões por quadro, comentários com autor, histórico de
  alterações, notificações, filtros salvos, exportação CSV/JSON/PDF
  e arquivamento com recuperação.
- **Engenharia:** MFA, logs
  estruturados, monitoramento, backup do PostgreSQL, testes de
  integração, CI/CD, testes de acessibilidade e política de retenção
  de dados.

## Critérios para considerar o Fluxo profissional

| Critério | Exigência |
| --- | --- |
| Funcionalidade | Todos os fluxos implementados testados |
| Persistência | Dados sobrevivem a reinicializações |
| Segurança | Testes de autorização e isolamento |
| Interface | Responsividade e acessibilidade |
| Qualidade | CI aprovado antes do deploy |
| Demonstração | Fluxo demonstrável sem dados fictícios no servidor |
| Documentação | Atualizada conforme o código |
| Produção | Deploy real e integrações verificadas |

## Banco de dados: SQLite local ou Postgres na nuvem

O Fluxo escolhe o banco pelo ambiente, sem mudar nada no código:

| Ambiente | Banco | Como |
| --- | --- | --- |
| Local (sem `DATABASE_URL`) | SQLite | Arquivo `./fluxo.db` (ou `DB_PATH`) |
| Vercel (`DATABASE_URL` definida) | Postgres (Neon) | URL `postgres://`, `postgresql://` ou `jdbc:postgresql://` convertida para JDBC |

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
  desenho do app. Criar conta exige o aceite explícito dos Termos e
  da Política de Privacidade (checkbox obrigatório; o servidor recusa
  o cadastro sem `aceiteTermos`, sem vazar existência de conta). O
  aceite fica registrado no banco com data/hora e versão aceita
  (`aceite_termos_em`/`aceite_termos_versao`, migração v9) na criação
  por e-mail e na criação via Google; contas anteriores à v9 ficam
  com NULL, sem data retroativa inventada. O
  rodapé da tela de login tem os links **Privacidade**
  (`/privacidade`), **Termos** (`/termos`) e **Cookies**
  (`/privacidade#cookies`) — páginas públicas exigidas pela tela de
  consentimento OAuth do Google. Um aviso dispensável informa que só
  há cookies/armazenamento essenciais (sessão e preferências), sem
  rastreamento nem analytics; a política nomeia cada um. O arquivo de verificação do Google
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
  e-mail (DB-backed), com decaimento: o contador recomeça do zero
  quando o bloqueio anterior já expirou ou quando não há falha há
  60 min — falhas antigas não deixam a conta travável para sempre.
  Trocar a senha (painel Configurações) revoga todas as sessões;
  "Encerrar outras sessões" revoga todas exceto a atual. Excluir a
  conta (botão em Configurações, `DELETE /api/auth/conta`): pede a
  senha atual quando a conta tem senha (conta só-Google exclui só com
  a confirmação) e apaga a conta e todos os dados dela — quadros,
  cartões, subtarefas, comentários, anexos, sessões e códigos; a
  sessão morre junto e o app volta ao login. Trocar a senha e
  excluir a conta limitam as tentativas de senha atual: 5 por
  usuário + 20 por IP em 15 min (429 depois disso). Rate limit:
  10 tentativas por IP+e-mail em 15 min + agregado 200/IP/15 min nas
  rotas públicas de e-mail/código (registrar, verificar, login,
  reenviar código, esqueci/redefinir senha); início e callback do
  Google têm 200/IP em 15 min; e 300/usuário + 200/IP em 15 min nas
  rotas de escrita de dados (GETs de dados não têm rate limit no
  banco; a guarda global abaixo vale para todas as rotas).
  Os contadores são incrementados atomicamente no banco (upsert),
  então valem entre instâncias sem perder incrementos nem estourar
  em inserção simultânea da mesma chave.
  **Proteção contra DDoS/abuso:** o DDoS volumétrico (milhões de
  requisições falsas) é absorvido na borda pela rede da Vercel, que
  fica na frente do app com mitigação própria — isso não é código
  do Fluxo. A camada do app rejeita abuso barato e cedo, sem gastar
  banco/CPU e sem bloquear uso legítimo: guarda global anti-flood
  por IP em memória (1.200 requisições/min por IP, balde próprio de
  300/min para o `/health`; 429 com `Retry-After` ao estourar),
  rodando antes de roteamento, banco e hash de senha — em memória
  de propósito, porque um upsert no banco por requisição viraria o
  próprio gargalo; o preço é ser por instância (no serverless o
  teto efetivo é limite × instâncias), complementando os rate
  limits exatos no banco acima. Limite de tamanho de corpo cortado
  pelo `Content-Length` antes da leitura (JSON 64 KiB → 413; upload
  de anexo mantém 6 MiB multipart, também limitado em streaming;
  corpo `chunked` sem Content-Length não é cortado por essa
  checagem). `Cache-Control`: API e `/health` com `no-store`;
  HTML/`fluxo.js`/`fluxo.css`/`sw.js` revalidando sempre (nome sem
  hash de versão — cache longo serviria versão velha após deploy);
  `manifest.json` 1 h e ícones do PWA 1 dia. Timeouts do Netty de
  60 s para leitura da requisição e escrita da resposta (anti
  slowloris/conexão presa, sem apertar upload/download de 5 MiB em
  rede lenta). Sem captcha nem WAF externo: os limiares são
  generosos para vários usuários atrás do mesmo IP/NAT nunca
  encostarem neles em uso normal.
  Headers de segurança (CSP, nosniff, DENY, no-referrer,
  Permissions-Policy) em todas as respostas — o HSTS vem do edge da
  Vercel, não do app. Anexos têm o tipo derivado por magic bytes
  (allowlist) e o download serve `application/octet-stream` fora dela.
  Sem as credenciais do Google, o botão fica desabilitado
  (`/api/auth/google` → 501); sem a chave do Resend,
  `/api/auth/config` responde `email: false` e a tela avisa da
  indisponibilidade — registrar e esqueci-senha continuam com a
  resposta genérica anti-enumeração (201/200) mesmo se o envio
  falhar, e só o reenvio de código para cadastro pendente devolve
  502 genérico quando o envio falha. O código de verificação nunca
  vai para o log.
- **Quadros:** criar, renomear, duplicar, arquivar/restaurar, excluir,
  listar. A API aceita uma cor de fundo por quadro (`cor`, `#RRGGBB`,
  na criação e na renomeação); a interface oferece o seletor só na
  criação do quadro — não há seletor de cor na barra do quadro nem
  na renomeação. Quadros arquivados ficam fora do seletor
  e podem ser restaurados ou excluídos definitivamente na visão
  Arquivados.
- **Colunas:** criar, renomear, excluir, reordenar (menu da coluna).
- **Cartões:** criar, editar (título, descrição, prioridade, data
  limite e coluna), mover entre colunas e reordenar por arrastar e
  soltar, excluir.
  O menu `⋮` de cada cartão abre os detalhes, sinaliza, marca como
  concluído, arquiva, copia o link direto do cartão
  (`?quadro=X&cartao=Y`, que abre o detalhe ao abrir) ou muda a
  prioridade — tudo pela API, sem ação decorativa. Cartões
  arquivados saem do quadro e podem ser restaurados ou excluídos
  definitivamente em Mais → Cartões arquivados. A descrição tem
  prévia Markdown (títulos, negrito, itálico, código, links e
  listas), renderizada com escape de HTML.
- **Gerenciamento de tarefas:** o modal de detalhe do cartão tem
  descrição, prazo, prioridade, **subtarefas** (checklist com
  progresso `✓ x/y` no cartão e na lista), **comentários** e
  **anexos** (guardados no banco — a Vercel não tem disco — máx.
  5 MiB por arquivo, 10 por cartão e cota total de 100 MiB por
  usuário; acima da cota o upload é recusado com aviso). O selo de
  prazo mostra
  "Hoje", "Amanhã", "Em X dias" ou "Atrasado há X dias".
- **Primeira experiência guiada:** conta nova sem quadros vê a tela
  vazia com a opção de criar o quadro modelo Consultório Médico em
  um clique (mesma API de criação de quadro, modelo
  `"consultorio"`).
- **Modelos na criação do quadro** (só colunas, sem cartões falsos):
  - **Quadro em branco** — A fazer / Em andamento / Concluído.
  - **Consultório Médico** — Agendado / Triagem / Em consulta /
    Concluído / Cancelado.
- **Layout (redesign):** sidebar com Quadros, Arquivados e
  Configurações (tema claro/escuro persistido e perfil da sessão),
  navbar com busca, sino de notificações e criação rápida,
  barra do quadro com seletor (a última opção, "＋ Novo quadro",
  abre a criação), Compartilhar (copiar link com
  `?quadro=id`) e menu Mais (novo quadro, renomear, arquivar,
  duplicar, excluir). O botão "＋ Adicionar outra" cria uma lista.
  Colunas com contador circular de cartões e menu `⋯` (renomear,
  mover, excluir).
- **Busca:** filtra em tempo real os cartões do quadro aberto por
  título, descrição, prioridade e prazo, e sugere outros quadros
  pelo nome (clicar abre o quadro) — ela não busca cartões de todos
  os quadros. Não altera nem exclui dados — limpar a busca restaura
  tudo.
- **Notificações:** o sino lista cartões atrasados e vencendo hoje
  (de todos os quadros), com a contagem de não lidas; abrir o painel
  marca como lido. Clicar numa notificação abre o quadro e o cartão.
- **Visualizações:** Kanban ou lista (mesmos dados; na lista, título
  e prioridade — e o prazo a partir de 769px; no celular a coluna de
  prazo fica oculta), alternância na barra flutuante do canto
  inferior direito.
- **Interface:** fundo com foto de bolhas laranja/branco na tela de
  login e na inicial (embutida no CSS), painéis em vidro claro
  (tema claro, padrão) ou vidro escuro (tema escuro), colunas com
  contador de cartões, cartões claros com etiquetas de prioridade
  (alta, média, baixa), estados vazios, toasts de confirmação/erro
  com fechamento manual, responsiva (sidebar recolhível no celular).
  As páginas legais (Privacidade/Termos) têm fundo branco com texto
  preto. Os modais têm armadilha de foco: Tab e Shift+Tab circulam
  só entre os elementos focáveis do modal aberto, o Esc fecha o
  modal do topo e, ao fechar, o foco volta para o elemento que o
  abriu. Acessibilidade: contraste WCAG AA corrigido nos botões e
  etiquetas, cartão focável com Enter/Espaço, renomear coluna e
  subtarefa operáveis por teclado, toasts com `aria-live` e rótulos
  (`aria-label`) nos botões só-ícone e nas cores.
- **PWA (app instalável):** `manifest.json` ("Fluxo — Quadro Kanban",
  `display: standalone`, cor do tema `#f59e0b`), ícones `icon-192.png` /
  `icon-512.png` (e `icon-maskable-512.png`) gerados da logo, e `sw.js`
  (service worker só-rede, sem cache — nenhuma resposta da API é
  cacheada). No Android/Chrome o navegador oferece "Instalar
  aplicativo"; no iOS, Compartilhar → "Adicionar à Tela de Início"
  (com `apple-touch-icon` e abertura em tela cheia). Sem offline: o
  app instalado precisa de rede.

### Animações — 19 princípios (incorporados)

Aplicação dos 19 princípios do reel de @ericsampx
("19 princípios de animação que deixam teu app com cara de caro",
8 dez 2026) — só os princípios, nada do visual do reel. Tudo é
leve e contido, na regra do projeto (sem bounce, sem pop):
placeholder, vizinhos e modal ficam em torno de 180–220 ms; o
assentamento do cartão movido dura 280 ms e concluir, mais rara e
marcada, 350 ms. Tudo respeita `prefers-reduced-motion` (as animações
de CSS são desligadas pelo bloco no fim do `fluxo.css` e as de JS
são guardadas por `movimentoReduzido()`).

- **Resposta rápida (6):** o cartão reage no instante do toque
  (`pointerdown`), antes de qualquer ida ao servidor.
- **Origem do toque (2):** o toque define a origem do transform
  do cartão; o modal cresce a partir do próprio cartão.
- **Escalonamento (3):** o cartão cresce levemente ao toque e ao
  assentar depois da soltura.
- **Achatar e esticar (4):** o assentamento achata e volta
  (`scale(1.06, 0.96)` → `scale(1, 1)`), sem exagero.
- **Efeito elástico (5):** o assentamento tem um único overshoot
  pequeno e rápido (curva com `1.25`), sem quicar.
- **Exagero (1):** contido — o assentamento destaca brevemente a
  escala e a sombra e termina no tamanho normal; nada de exagero
  grande.
- **Antecipação (7):** o espaço fantasma cresce na coluna de
  destino antes da soltura.
- **Lei de Fitts (8):** a coluna inteira é o alvo da soltura e
  fica destacada enquanto o cartão passa sobre ela.
- **Entrada e saída suaves (9):** modais entram com fade e leve
  subida; o modal do cartão ainda encolhe de volta ao fechar.
- **Lei de Hick (10):** nada muda — um menu por vez, poucas
  opções simultâneas na tela, como já era.
- **Continuidade (11):** o detalhe do cartão cresce a partir do
  cartão (FLIP) e volta para ele ao fechar.
- **Movimento em curva (12):** não aplicado — o arraste usa o
  HTML5 drag-and-drop nativo e o navegador desenha a imagem
  arrastada; não há como controlar a trajetória dela. O
  placeholder e o destaque da coluna cumprem o papel de guiar
  o movimento.
- **Destaque do diferente (13):** cartão movido, cartão
  concluído e coluna-alvo ganham destaque; o resto fica neutro.
- **Tempo certo (14):** abrir/placeholder dura 180–220 ms, o
  assentamento do cartão movido dura 280 ms e concluir dura 350 ms.
- **Animação que dá para interromper (15):** Esc cancela o
  arraste (nativo), soltar fora da coluna não move nada, e
  abrir/fechar o modal cancela a animação em curso.
- **Ação secundária (16):** os cartões vizinhos deslizam (FLIP)
  para abrir espaço ao placeholder.
- **Profundidade (17):** o cartão arrastado fica elevado
  (sombra) e a coluna-alvo também.
- **Frequência de uso (18):** ações frequentes são mais curtas
  e sutis; as raras (concluir) são um pouco mais marcadas.
- **Regra do pico e do fim (19):** a soltura é o destaque (anel
  que some); o estado final é o cartão normal, com os contadores
  atualizados.

### Estilo de interação (incorporado)

Aplicação do estilo visual do reel de @rafanagatani
("dashboard-white", 6 dez 2026) — só o idioma de
selecionado/ativo dele, aplicado à interação: cartão selecionado,
coluna ativa, coluna-alvo da soltura, campos e contagem das
colunas. Botões, backend, fundo e identidade laranja/vidro do
Fluxo não mudam; o projeto não vira monocromático e a "gosma" de
vidro do reel (decorativa, sem função) não entra.

- **Cartão selecionado:** inversão — fundo escuro e texto claro
  — enquanto o detalhe do cartão está aberto; a coluna dele fica
  ativa com o cabeçalho em pílula escura e o contador invertido
  (número escuro sobre fundo claro). Na visão em lista, a linha
  selecionada inverte do mesmo jeito. O ⋯ da coluna só muda a cor
  do texto dentro da pílula escura, para continuar legível — não
  é redesenho de botão.
- **Coluna-alvo da soltura:** o destaque âmbar virou inversão —
  véu escuro e anel fino escuro; o comportamento (a coluna inteira
  é o alvo) não muda, e o placeholder âmbar continua.
- **Campos:** o título do cartão no modal ganhou borda fina e
  canto mais arredondado; a busca já era pílula com borda fina e
  sombra suave, então não muda. Os rótulos pequenos em cinza dos
  modais já seguiam o padrão do reel.
- **Contagem das colunas:** número mais pesado (peso 800; 11px na
  base mobile e 15px a partir de 769px), no padrão dos números
  grandes do reel.
- **Limite honesto:** o vídeo não mostra hover, clique, arrastar
  nem foco (não há cursor nem interação em andamento), então
  nenhum desses estados foi copiado dele. O foco do título do
  cartão usa a inversão como adaptação, não como algo visto no
  vídeo; o hover do cartão selecionado só mantém a inversão.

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

> Nesta VM não há Docker para validar a imagem localmente; o CI tem
> um job `docker build` e o deploy de produção na Vercel constrói a
> partir deste `Dockerfile` (Gradle 8.14 + JDK 17).

### Variáveis de ambiente

| Variável | Padrão | Descrição |
| --- | --- | --- |
| `DATABASE_URL` | — | URL do Postgres (`postgres://`, `postgresql://` ou `jdbc:postgresql://`; formato do Neon). Quando definida, manda sobre o SQLite. Obrigatória na Vercel. |
| `PORT` | `8080` | Porta do servidor (a Vercel injeta `PORT`). |
| `DB_PATH` | `fluxo.db` | Caminho do banco SQLite (só quando não há `DATABASE_URL`) |
| `APP_BASE_URL` | — | URL pública do app (ex.: `https://fluxo-elisonaraujos-projects.vercel.app`). Obrigatória só quando o Google está configurado, inclusive local (fail-fast no boot sem ela, para o redirect do OAuth sair certo); sem Google, é opcional. Local: `http://localhost:8080` (o callback local usa essa URL). |
| `GOOGLE_CLIENT_ID` / `GOOGLE_CLIENT_SECRET` | — | Credenciais OAuth do Google Cloud (console.cloud.google.com/apis/credentials). Sem elas, o login com Google fica desabilitado (501). Redirect URI: `<APP_BASE_URL>/api/auth/google/callback`. |
| `RESEND_API_KEY` | — | Chave da API do Resend (envio dos códigos por e-mail). Sem ela, `/api/auth/config` responde `email: false`; registrar/esqueci-senha mantêm a resposta genérica e só o reenvio para cadastro pendente devolve 502 genérico se o envio falhar. |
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
     integração injeta `DATABASE_URL` (e `DATABASE_URL_UNPOOLED`,
     que o app não lê) automaticamente nas variáveis do projeto.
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
   e-mail) — e `APP_BASE_URL` com a URL pública do app. Sem as
   credenciais do Google/Resend, o login fica limitado (Google
   desabilitado, e-mail sem envio); mas, se o Google estiver
   configurado sem `APP_BASE_URL`, o boot falha de propósito
   (fail-fast).
5. **Deploy** e abrir `https://fluxo-elisonaraujos-projects.vercel.app/health`
   (ou `https://fluxo-wheat-two.vercel.app/health`) — tem que
   responder `{"status":"ok"}`.

### Limites do plano gratuito (Hobby, verificado em 2026-12-06)

- **Vercel Hobby:** 4 h de CPU ativa, 360 GB-hora de memória
  provisionada e 1 milhão de invocações por mês; sem tráfego por
  5 min a instância desliga — a primeira requisição depois disso
  demora alguns segundos (cold start da JVM).
- **Neon gratuito:** ~0,5–1 GB de armazenamento, ~100 h de
  computação por mês, 1 projeto; o banco pausa após 5 min sem uso
  e acorda na primeira conexão (alguns segundos).

## API

Base: `http://localhost:8080/api`. As respostas da API são JSON,
exceto páginas públicas (HTML), arquivo de verificação (texto),
redirects do Google, download de anexo (binário) e respostas 204
sem corpo. Erros devolvem `{"erro": "..."}` com 400 (entrada
inválida), 401 (sem sessão), 403 (origem não permitida ou login com
e-mail não verificado), 404 (recurso não encontrado), 413 (anexo
grande demais), 429 (rate limit), 500 (erro interno), 501 (recurso
não configurado, ex.: Google sem credenciais), 502 (falha de envio
no reenvio de código) ou 503 (banco indisponível). **As rotas de
dados `/api/*` e as rotas de conta (`/api/auth/eu`, trocar senha,
encerrar sessões, excluir conta) exigem o cookie de sessão HttpOnly
`fluxo_sessao`** (o header `Authorization: Bearer` não é aceito) e
só enxergam os dados da conta logada — sem cookie, 401; recurso de
outra conta, 404. Escritas (`POST`/`PUT`/`PATCH`/`DELETE`) com
`Origin` de outro site dão 403 (CSRF).

Paginação: `GET /api/quadros`, `GET /api/quadros/arquivados`,
`GET /api/cartoes/{id}/subtarefas`,
`GET /api/cartoes/{id}/comentarios` e
`GET /api/cartoes/{id}/anexos` aceitam `?limit=` e `?offset=`
(padrão `limit=100`, `offset=0`, teto `limit=200`); a resposta
continua um array e traz o total em `X-Total-Count`; parâmetros
inválidos dão 400. `GET /api/quadros/{id}` e
`GET /api/quadros/{id}/cartoes-arquivados` não são paginados.

### Autenticação (`/api/auth/*`)

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/api/auth/config` | `{"google": bool, "email": bool}` conforme as variáveis |
| `POST` | `/api/auth/registrar` | Cria a conta: `{email, senha, nome?, aceiteTermos}` — sem o aceite dos Termos/Privacidade, 400 antes de qualquer consulta à conta; passadas as validações (e-mail, senha, MX, rate limit), a resposta sobre a existência da conta é **sempre 201** genérico, sem revelar se o e-mail já existe. O nome é opcional; vazio, usa o prefixo do e-mail. |
| `POST` | `/api/auth/verificar` | Confirma o código: `{email, codigo}` → `{usuario}` + cookie de sessão HttpOnly |
| `POST` | `/api/auth/login` | `{email, senha}` — só com e-mail verificado; login de não-verificada **não** reenvia código (403 orientando o botão de reenvio); responde `{usuario}` + cookie de sessão HttpOnly |
| `POST` | `/api/auth/reenviar-codigo` | Reenvia o código: `{email}` — para cadastro pendente, intervalo mínimo de 60 s (429 antes disso) e falha no envio → 502 genérico (sem detalhe interno); e-mail inexistente, já verificado ou de outro provider → 200 genérico |
| `POST` | `/api/auth/logout` | Revoga a sessão atual e limpa o cookie |
| `POST` | `/api/auth/trocar-senha` | `{senhaAtual, novaSenha}` — exige a senha atual (máx. 5 tentativas/usuário + 20/IP em 15 min, balde compartilhado com excluir conta → 429); revoga TODAS as sessões, inclusive a atual (o frontend volta ao login). Contas Google (sem senha) → 400. |
| `POST` | `/api/auth/revogar-todas` | Revoga todas as sessões exceto a atual ("encerrar outras sessões"). |
| `DELETE` | `/api/auth/conta` | Exclui a conta logada e todos os dados dela: `{senhaAtual?}` — exige a senha atual quando a conta tem senha (errada ou ausente → 400; máx. 5 tentativas/usuário + 20/IP em 15 min, balde compartilhado com trocar senha → 429); conta só-Google exclui só com a confirmação. Revoga a sessão e limpa o cookie. |
| `GET` | `/api/auth/eu` | `{id, email, nome, provider, emailVerificado}` da sessão |
| `POST` | `/api/auth/esqueci-senha` | `{email}` — para e-mail válido e dentro do rate limit, sempre 200 genérico (não revela se a conta existe), mesmo se o envio falhar |
| `POST` | `/api/auth/redefinir-senha` | `{email, codigo, novaSenha}` — reusa `codigos_verificacao` (um código por e-mail: redefinir invalida o código de cadastro e vice-versa) e marca o e-mail como verificado; revoga todas as sessões |
| `GET` | `/api/auth/google` | Inicia o OAuth do Google (redirect; sem credenciais → 501) |
| `GET` | `/api/auth/google/callback` | Callback do Google — emite a sessão em cookie HttpOnly e devolve o app (`/`). Vinculação estrita: e-mail verificado com outro provider, ou mesmo provider com outro `sub`, dá conflito (nada criado/vinculado, nenhuma sessão); exceção: conta de e-mail nunca verificada é convertida em conta Google quando o Google confirma o e-mail. E-mail não verificado pelo Google não cria conta. |

### Quadros, colunas, cartões e tarefas

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/health` | `{"status":"ok"}` (com ping no banco); banco sem responder → 503 |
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
| `PUT` | `/api/cartoes/{id}/estado` | Estado do cartão (Fase 1): `{sinalizado?, concluido?, arquivado?}` — só os campos presentes mudam; arquivar tira o cartão do quadro sem apagar subtarefas, comentários nem anexos |
| `GET` | `/api/quadros/{id}/cartoes-arquivados` | Cartões arquivados do quadro, para restaurar ou excluir definitivamente |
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
| `POST` | `/api/cartoes/{id}/anexos` | Upload multipart (campo `arquivo`, máx. 5 MiB → 413; máx. 10 por cartão; cota total de 100 MiB por usuário → 400) |
| `GET` | `/api/anexos/{id}` | Abre o anexo (`inline` para imagem/PDF, `attachment` para o resto) |
| `DELETE` | `/api/anexos/{id}` | Exclui o anexo |

Prioridade: `baixa`, `media` ou `alta`. Data limite: `AAAA-MM-DD`.
Cor: hexadecimal `#RRGGBB`. O cartão na listagem traz o progresso
do checklist (`subtarefasTotal` / `subtarefasConcluidas`).

## Estrutura

```
fluxo/
├── .github/workflows/ci.yml    # CI: gradle test + node --check do frontend + docker build
├── .gitignore
├── README.md                   # este arquivo
├── build.gradle.kts            # Kotlin 2.4.21, Ktor 3.6.2, SQLite 3.54.1.0, Postgres 42.7.15, JDK 17
├── settings.gradle.kts
├── Dockerfile                  # deploy (Vercel, Container preset; Gradle 8.14 + JDK 17)
├── src/main/kotlin/com/fluxo/
│   ├── Anexos.kt               # tipo por magic bytes, limites, download
│   ├── Application.kt          # main + configuração do Ktor
│   ├── Autenticacao.kt         # senhas (PBKDF2), tokens, códigos, e-mail (MX), rate limit no banco
│   ├── CabecalhosSeguranca.kt  # headers de segurança e CSP
│   ├── Database.kt             # SQLite local ou Postgres (DATABASE_URL) + migrações v1–v9
│   ├── EmailFluxo.kt           # envio de códigos via Resend
│   ├── GoogleOAuth.kt          # OAuth2 do Google (code flow + userinfo)
│   ├── GuardaAntiFlood.kt      # guarda anti-DDoS/abuso por IP, limite de corpo, Cache-Control
│   ├── HttpFluxo.kt            # cliente HTTP (token do Google, Resend)
│   ├── Modelos.kt              # DTOs, modelos de quadro, validação
│   ├── Repositorio.kt          # CRUD de quadros, colunas e cartões
│   ├── RepositorioAuth.kt      # usuários, sessões, códigos, adoção de órfãos, excluir conta
│   ├── Rotas.kt                # API REST (com guarda de auth por rota)
│   └── RotasAuth.kt            # rotas /api/auth/*
├── src/main/resources/static/
│   ├── index.html              # estrutura do frontend
│   ├── fluxo.css               # estilos (Fase 1: separado do index.html)
│   ├── fluxo.js                # frontend (Fase 1: separado do index.html)
│   ├── manifest.json           # PWA (nome, display standalone, ícones)
│   ├── sw.js                   # PWA (service worker só-rede, sem cache)
│   ├── icon-192.png            # PWA (ícone 192x192, da logo)
│   ├── icon-512.png            # PWA (ícone 512x512, da logo)
│   ├── icon-maskable-512.png   # PWA (ícone maskable 512x512)
│   ├── privacidade.html        # Política de Privacidade (/privacidade)
│   ├── termos.html             # Termos de Serviço (/termos)
│   └── googlea68731363b5e2388.html  # verificação do Google Search Console
└── src/test/kotlin/com/fluxo/
    ├── FluxoTest.kt            # testes JUnit 5, SQLite (migrações v1–v9, estado do cartão v8, aceite datado v9, arquivamento, PWA, páginas legais)
    ├── FluxoPostgresTest.kt    # testes no dialeto Postgres via H2
    └── SegurancaTest.kt        # testes de segurança (auth, rate limit, guarda anti-flood, headers/cache, bloqueio com decaimento, excluir conta)
```

## Testes

```bash
gradle test
```

> `./gradlew` **não existe** neste repositório (sem wrapper) — o
> comando é `gradle test`, com Gradle e JDK 17 instalados (a imagem
> Docker fixa Gradle 8.14 + JDK 17; sem wrapper, a versão local do
> Gradle é a instalada na máquina).

Os testes rodam nos dois lugares (Fase 1): **no CI**, pelo GitHub
Actions (`.github/workflows/ci.yml`, que também valida o frontend
com `node --check` e o `Dockerfile` com `docker build`), e
**localmente**, com `gradle test` na máquina. Sem o CI verde, nenhum
deploy é considerado validado.

Verificação local feita aqui (2026-12-12, sobre a branch `muse-fluxo-antiddos-2026-12-12`): **suíte 143/143** (SQLite + Postgres via H2 em modo PostgreSQL — migrações v1–v9, aceite datado dos termos, auth, rate limit no banco, guarda anti-flood, bloqueio progressivo com decaimento, excluir conta, PWA, páginas legais), **e2e 207/207** no SQLite (servidor no ar, auth completa com código carimbado no banco de teste, isolamento por usuário, tarefas com subtarefas/comentários/anexos, arquivamento e duplicação, persistência após reiniciar, páginas legais públicas, headers de segurança e Cache-Control, limite de corpo 413, bloqueio progressivo de login, trocar-senha e revogar-todas, consumo atômico do código, rate limit de escrita e do callback, anexos por magic bytes) + **e2e 55/55** no caminho Postgres (servidor com `DATABASE_URL` apontando para o H2 em modo PostgreSQL) + **teste de frontend 157/157** em jsdom (layout, tema, páginas legais, login, Configurações e armadilha de foco dos modais — `~/workspace/fluxo-scripts/fluxo-domtest/`). O CI foi verificado verde na `main` em 2026-12-11 (runs em `c38688bb`, `f330607` e `207caece`, todos `success`); o status do run da main atual não foi reconfirmado nesta auditoria do README.

> Não verificado localmente: o fluxo real do Google e do Resend (sem credenciais nesta VM) e a conexão real com o Neon (o caminho Postgres foi validado contra o H2 em modo PostgreSQL). O deploy na Vercel é verificado a cada envio (`/health` e as páginas nos dois domínios). Nesta VM o `gradle test` não roda direto (o sandbox bloqueia TCP entre processos JVM); a verificação local usa `kotlinc` + JUnit Console. Rodar o `gradle test` na máquina/CI antes do merge.

## Próximos passos (v2)

- Membros e atribuição de cartões (hoje já existem várias contas
  isoladas, mas o Compartilhar só copia o link — não há equipes,
  convites, permissões por quadro nem responsáveis).
- Lembretes com data/hora (hoje o sino só cobre prazo vencido/hoje).

## Pendências de segurança (para decisão — não entram nesta rodada)

Auditoria de 2026-12-07 (branch `muse-fluxo-seguranca-2026-12-07`):

- **MFA/2FA, captcha e WAF** — não implementados; aguardam decisão.
- **CSP com `'unsafe-inline'`** — a CSP não libera hosts externos,
  mas ainda usa `script-src 'self' 'unsafe-inline'` e
  `style-src 'self' 'unsafe-inline'` (script inline de tema e
  estilos inline); remover é endurecimento futuro.
- **Token em cookie HttpOnly** — feito na revisão lote 3 (2026-12-07):
  a sessão vive no cookie HttpOnly `fluxo_sessao` (`SameSite=Lax`,
  `Secure` em HTTPS — pela base configurada ou pelo scheme/
  `X-Forwarded-Proto` da requisição, então não sai sem `Secure`
  atrás do proxy mesmo sem `APP_BASE_URL` —, 7 dias); o corpo da resposta não traz mais o
  token, o `Authorization: Bearer` não é aceito e as escritas exigem
  `Origin` própria (CSRF).
- **Paginação/N+1** — feito no lote 2 (2026-12-07): listagens
  paginadas (padrão 100, teto 200, `X-Total-Count`) e fim do N+1
  colunas→cartões.
- **Rate limit no banco** — feito no lote 2 (2026-12-07) e tornado
  atômico entre instâncias em 2026-12-12: limites em `limites_rate`
  com incremento por upsert em um único comando SQL, persistem entre
  restarts e valem entre instâncias (mesmo banco Postgres na Vercel).
