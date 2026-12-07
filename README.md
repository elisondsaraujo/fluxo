# Fluxo — Quadro Kanban

**Fluxo** é um quadro Kanban real e funcional: crie quadros, organize o
trabalho em colunas e cartões, arraste cartões entre colunas e acompanhe
prazos e prioridades.

O projeto nasceu de uma engenharia reversa do conceito de Kanban
(cartões e colunas para controlar fluxos de trabalho), com o estudo de
caso de um consultório médico — e foi reconstruído do zero como produto,
não como exercício de aula.

> **v1 é uso individual, sem login.** Não há autenticação nem
> multiusuário ainda — isso está nos próximos passos. O app começa
> vazio, pronto para uso real: não há cartões nem quadros de demonstração.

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

- **Quadros:** criar, renomear, duplicar, arquivar/restaurar, excluir,
  trocar a cor de fundo (cores prontas ou personalizada com o seletor
  de cor), listar. Quadros arquivados ficam fora do seletor e podem
  ser restaurados ou excluídos definitivamente na visão Arquivados.
- **Colunas:** criar, renomear, excluir, reordenar (menu da coluna).
- **Cartões:** criar, editar (título, descrição, prioridade, data
  limite), mover entre colunas e reordenar por arrastar e soltar, excluir.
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
  Configurações (tema claro/escuro persistido e perfil do usuário),
  navbar com busca global, sino de notificações e criação rápida,
  barra do quadro com seletor, cores, Compartilhar (copiar link com
  `?quadro=id`) e menu Mais (renomear, arquivar, duplicar, excluir).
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
   Sem ela, o app usa SQLite efêmero e perde os dados.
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
(recurso não encontrado).

| Método | Rota | Descrição |
| --- | --- | --- |
| `GET` | `/health` | `{"status":"ok"}` (com ping no banco) |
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
| `GET` | `/api/anexos/{id}` | Download do anexo |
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
│   ├── Database.kt             # SQLite local ou Postgres (DATABASE_URL) + migrações
│   ├── Modelos.kt              # DTOs, modelos de quadro, validação
│   ├── Repositorio.kt          # CRUD de quadros, colunas e cartões
│   └── Rotas.kt                # API REST
├── src/main/resources/static/
│   └── index.html              # frontend (arquivo único, sem build)
└── src/test/kotlin/com/fluxo/
    ├── FluxoTest.kt            # 33 testes (JUnit 5, SQLite)
    └── FluxoPostgresTest.kt    # 19 testes (JUnit 5, dialeto Postgres via H2)
```

## Testes

```bash
gradle test
```

> `./gradlew` **não existe** neste repositório (sem wrapper, igual ao
> Vendi) e o `gradle test` precisa rodar numa máquina com Gradle ou no
> CI antes de considerar um deploy validado — nesta VM a verificação
> usa `kotlinc` + JUnit Console (ver `~/workspace/fluxo-scripts/`).

Verificação local feita aqui: **52/52 testes** (33 no caminho
SQLite + 19 no caminho Postgres, via H2 em modo PostgreSQL),
**e2e 57/57** no SQLite (servidor no ar, API exercitada, tarefas
com subtarefas/comentários/anexos, arquivamento e duplicação,
persistência após reiniciar) + **e2e 23/23** no caminho Postgres
(servidor com `DATABASE_URL` apontando para o H2 em modo
PostgreSQL) + **teste de frontend 30/30** em jsdom (busca, lista,
tema, notificações, compartilhar, arquivar/restaurar/duplicar pela
UI, prazos relativos e modal de detalhe com subtarefas e comentários).

> Não verificado localmente: conexão real com o Neon (sem conta) e
> o deploy real na Vercel (sem Docker nesta VM e sem conta). O
> caminho Postgres foi validado por compilação, revisão e testes
> contra o H2 em modo PostgreSQL — rodar o `gradle test` e o
> primeiro deploy é o passo que falta.

## Próximos passos (v2)

- Login multiusuário (email + senha, como no Vendi) e quadros por usuário.
- Membros e atribuição de cartões (o Compartilhar hoje só copia o
  link — não há convites nem permissões, porque o app é de uso
  individual sem login).
- Gerenciamento de tarefas no cartão: subtarefas, comentários e
  anexos (entregue na v3).
- Arquivar cartões em vez de excluir.
- Lembretes com data/hora (hoje o sino só cobre prazo vencido/hoje).
