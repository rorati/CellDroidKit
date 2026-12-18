<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/banner-readme-pt-br-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/brand/banner-readme-pt-br-light.svg">
    <img alt="CellDroidKit" src="docs/brand/banner-readme-pt-br-light.svg" width="100%">
  </picture>
</p>

<h1 align="center">CellDroidKit</h1>

<p align="center">
  Central Android modular feita em <strong>Material 3 Expressive</strong> para utilitários de console, módulos verificados opcionais e integração local com o <a href="https://github.com/aldostools/webMAN-MOD"><strong>webMAN MOD</strong></a>.
</p>

<p align="center">
  <a href="README.md">🇺🇸 English</a> &nbsp;|&nbsp; 🇧🇷 <strong>Português</strong>
</p>

<p align="center">
  <img alt="Status: Em Desenvolvimento" src="https://img.shields.io/badge/Status-Em%20Desenvolvimento-5E35B1?style=flat-square">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <img alt="Material 3 Expressive" src="https://img.shields.io/badge/Material%203-Expressive-6750A4?style=flat-square">
  <img alt="Idiomas: PT-BR / EN" src="https://img.shields.io/badge/Idiomas-PT--BR%20%2F%20EN-0070D1?style=flat-square">
  <img alt="Licença GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square">
</p>

---

## Visão geral

O **CellDroidKit** é um aplicativo Android modular pensado para reunir utilitários de console, módulos extras opcionais e conexão local com o Console em um só lugar.

Tudo roda diretamente no seu aparelho com visual **Material 3 Expressive**, navegação por gestos fluida e suporte completo em português e inglês — sem nuvem, sem excesso de telas e sem processos ocultos consumindo bateria.

> [!NOTE]
> **Em desenvolvimento ativo — ainda sem lançamento público:** o CellDroidKit ainda está recebendo suas ferramentas principais. O primeiro lançamento oficial (APK assinado no GitHub Releases) será publicado assim que o **PKG Studio** estiver embutido no aplicativo.

---

## Destaques

- **Central de Ferramentas e Navegação Fluida**
  - Tela inicial com cards de acesso rápido às ferramentas do app, módulos instalados, atalho direto para o **wMANdroid** e **Mais módulos**.
  - Deslize horizontal interativo entre **Ferramentas**, **Módulos** e **Configurações** sincronizado com a barra inferior, além de abertura animada e guia de boas-vindas no primeiro uso.

- **Conexão com o Console e Varredura Automática no Wi-Fi**
  - Ao abrir o aplicativo, o CellDroidKit procura automaticamente um Console com **webMAN MOD** ativo na sua rede Wi-Fi.
  - Se o **wMANdroid** já estiver conectado a um Console, o CellDroidKit detecta e conecta sozinho.
  - Também permite conexão manual por IP, porta personalizada, senha opcional de administrador, leitura automática do apelido do Console e salvamento de múltiplos perfis.

- **Módulos Opcionais Verificados**
  - Instale, atualize ou remova módulos adicionais (`.cdk`) sob demanda conforme a sua necessidade.
  - Todos os módulos passam por verificação de assinatura digital antes de abrir.

- **Perfis de Desempenho**
  - Aba dedicada **Desempenho** nas Configurações para alternar entre **Potência** (máxima velocidade) e **Leveza** (menos bateria e aquecimento), já preparada para as ferramentas embutidas.

- **Pasta Organizada no Armazenamento**
  - Cria a pasta `/CellDroidKit` diretamente na raiz do armazenamento interno do celular, separando os arquivos em subpastas automáticas para cada ferramenta.

- **Aparência, Idioma e Notificações**
  - Temas Claro, Escuro e Automático do sistema, modo **Preto puro (AMOLED)** para telas OLED e Cores Dinâmicas no Android 12+.
  - Troca rápida de idioma (**Português (Brasil)** / **English**) diretamente nas Configurações do app.
  - Avisos ampliados dentro do app combinados com notificações nativas do sistema Android.

- **Zero Atividade Ociosa em Segundo Plano**
  - Ao sair do app, nada continua rodando em segundo plano (nem a conexão com o Console), a menos que exista uma tarefa em andamento.

---

## Próximos passos

- **PKG Studio Embutido**: suíte completa de criação, inspeção e gerenciamento de pacotes integrada diretamente ao CellDroidKit e conectada à aba **Desempenho**.
- **Envio Direto para o Console**: servir pacotes do celular diretamente para o Console pela rede Wi-Fi local.
- **Primeiro Lançamento Oficial**: publicação de APKs assinados de release e catálogo de módulos no GitHub Releases após a integração do PKG Studio.

---

## Aplicativo complementar — wMANdroid

Para controle remoto diário e monitoramento completo do Console com [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD), conheça também o [**wMANdroid**](https://github.com/rorati/wMANdroid).

O CellDroidKit traz um atalho dedicado do **wMANdroid** na tela de Ferramentas e aproveita automaticamente a conexão ativa dele na mesma rede Wi-Fi.

---

## Requisitos

- **Android 8.0** ou superior.
- **Opcional (para funções conectadas):** Console na mesma rede Wi-Fi local com o plugin [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD) ativo.

---

## Identidade visual (`docs/brand/`)

Os ativos vetoriais oficiais do **Media Kit do CellDroidKit** ficam em [`docs/brand/`](docs/brand/):

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/logo-horizontal-white.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/brand/logo-horizontal-black.svg">
    <img alt="Logotipo CellDroidKit" src="docs/brand/logo-horizontal-black.svg" width="240">
  </picture>
</p>

| Arquivo | Finalidade |
|---|---|
| `banner-readme-light.svg` / `banner-readme-dark.svg` | Banners de cabeçalho do README em inglês (claro / escuro) |
| `banner-readme-pt-br-light.svg` / `banner-readme-pt-br-dark.svg` | Banners de cabeçalho do README em português (claro / escuro) |
| `github-social-light.svg` / `github-social-dark.svg` | Capas sociais `1280×640` para o GitHub (claro / escuro) |
| `logo-horizontal-white.svg` / `logo-horizontal-black.svg` | Logotipo horizontal com nome completo |
| `logo-vertical-white.svg` / `logo-vertical-black.svg` | Logotipo vertical empilhado com nome completo |
| `symbol-white.svg` / `symbol-black.svg` | Símbolo isolado da marca |
| `adaptive-foreground.svg` / `adaptive-monochrome.svg` / `app-icon.svg` | Camadas de ícone adaptativo Android e ícone `512×512` |

---

## Créditos

- [**Morphe**](https://github.com/MorpheApp/morphe-manager) (`GPL-3.0`) — animação de entrada e saída de telas (*Shared Axis Z*) adaptada do Morphe e inspiração de interface.
- [**Apache Commons Compress**](https://commons.apache.org/proper/commons-compress/) (`Apache-2.0`) e [**XZ for Java (Tukaani)**](https://tukaani.org/xz/java.html) — suporte a compressão e extração de arquivos.
- **AndroidX / Jetpack Compose & Material 3** (`Apache-2.0`) e **Kotlin** (`Apache-2.0`) — base de interface Android e bibliotecas principais.
- Os avisos legais completos de terceiros e referências de formatos de código aberto estão listados em [`NOTICE`](NOTICE).

---

## Licença e aviso

Distribuído sob a licença **[GNU General Public License v3.0](LICENSE)**.

O **CellDroidKit** é um projeto independente de código aberto criado para o ecossistema da comunidade [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD) e não possui afiliação, patrocínio ou endosso de fabricantes de hardware ou detentores de marcas proprietárias.
