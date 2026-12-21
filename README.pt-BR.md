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
  <a href="https://github.com/rorati/CellDroidKit/releases/latest"><img alt="Versão: v1.3.1" src="https://img.shields.io/badge/Vers%C3%A3o-v1.3.1-5E35B1?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <img alt="Material 3 Expressive" src="https://img.shields.io/badge/Material%203-Expressive-6750A4?style=flat-square">
  <img alt="Idiomas: PT-BR / EN / ES" src="https://img.shields.io/badge/Idiomas-PT--BR%20%2F%20EN%20%2F%20ES-0070D1?style=flat-square">
  <img alt="Licença GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square">
</p>

---

## Visão geral

O **CellDroidKit** é um kit Android modular que reúne ferramentas de pacotes, imagens de disco e saves, módulos verificados opcionais e conexão local com o Console em um só lugar.

Tudo roda diretamente no seu aparelho com visual **Material 3 Expressive**, navegação por gestos fluida e suporte completo em português, inglês e espanhol — sem nuvem, sem excesso de telas e sem processos ociosos em segundo plano.

---

## Download

Baixe o **[APK assinado](https://github.com/rorati/CellDroidKit/releases/latest)**. O mesmo arquivo funciona em aparelhos com arquitetura `arm64-v8a`, `armeabi-v7a` ou `x86_64`.

---

## Destaques

Abra o histórico detalhado de tarefas em qualquer aba. Em Configurações, arraste as ferramentas para definir a ordem e pesquise um idioma ou siga o idioma do sistema. O botão de pasta na aba Módulos importa arquivos `.cdk` locais.

- **Central de ferramentas**
  - Cards de acesso rápido para o **PKG Studio**, o **ISO Tools**, o **Save Tools**, os módulos instalados, o atalho do **wMANdroid** e **Mais módulos**.
  - Deslize horizontal entre **Ferramentas**, **Módulos** e **Configurações**, layouts adaptados para retrato e paisagem, transições Shared Axis e telas de boas-vindas na primeira abertura.

- **PKG Studio (incluído no app)**
  - Abra qualquer `.pkg` e veja um resumo claro: ícone, título, tipo de conteúdo, região, versão, firmware mínimo, tamanho e se precisa de licença.
  - Inspecione, verifique e audite pacotes antes de instalar; extraia tudo ou só os arquivos escolhidos.
  - Crie pacotes a partir de pastas, converta o tipo do pacote, aplique patches, mescle base + atualização + DLC, compare pacotes e divida/junte arquivos grandes para pendrives FAT32.
  - Editor de `PARAM.SFO` guiado e avançado, com backup automático e exportação de relatório.

- **ISO Tools (incluído no app)**
  - Inspecione, audite, compare e calcule hashes de imagens de disco, com verificação contra `.ird`, `.dat` do Redump e `.sfv`.
  - Extraia, crie (a partir de pasta, árvore personalizada, reconstrução por IRD ou em lote) e divida/junte conjuntos `.iso.0+` e `.66600+`.
  - Converta e faça manutenção: CSO, CHD, mesclagem de BIN/CUE, patches PPF, ECM/CCD/MDS/PBP, playlists M3U, PSARC, MSELF e mais.
  - Renomeie imagens com as tags do **webMAN MOD** e exporte capas e arquivos auxiliares.

- **Save Tools (incluído no app)**
  - Consulte detalhes dos saves, crie e verifique backups em ZIP e restaure cópias locais ou pelo Console na rede local.
  - Gerencie cartões de memória virtuais e edite cópias dos saves com o editor hexadecimal e a busca de valores.

- **Conexão com o Console e envio seguro**
  - Encontra o Console com **webMAN MOD** na rede local ao abrir o app ou ao tocar em **Conectar** — nunca em segundo plano.
  - Toque no chip do Console para ver o status e a **temperatura da CPU e do RSX**.
  - Envio direto e seguro por FTP (arquivo temporário, conferência de tamanho e backup com reversão antes de sobrescrever).

- **Tarefas e histórico em tempo real**
  - Notificações de progresso com percentual e botão **Cancelar**, além do painel **Tarefas e histórico** dentro do app.
  - Deslize para dispensar avisos e notificações concluídas.

- **Módulos verificados opcionais**
  - Explore, instale, atualize ou remova módulos `.cdk` do catálogo público e assinado — sem conta e sem token.
  - Todo módulo é verificado por assinatura digital antes de ser aberto.

- **Cofre de chaves local e criptografado**
  - Funções que exigem chaves criptográficas usam **somente as chaves que você mesmo importa**. Elas ficam criptografadas no seu aparelho e nunca saem dele. **Nenhuma chave vem embutida no app.**

- **Desempenho, aparência e idioma**
  - Perfis de desempenho **Auto**, **Potência**, **Equilibrado** e **Leveza**, com controle de threads.
  - Temas Claro, Escuro e do Sistema, modo **Preto puro (AMOLED)** e Cores dinâmicas no Android 12+.
  - Troca de idioma dentro do app: **Português (Brasil)**, **English** e **Español**.

- **Pasta organizada e zero atividade ociosa**
  - Pasta `/CellDroidKit` na raiz do armazenamento interno, com uma subpasta para cada ferramenta.
  - Nada continua rodando em segundo plano sem uma tarefa ativa.

---

## Ferramentas opcionais

Estes módulos usam a API 2 do CellDroidKit 1.3.1. PKG Studio, ISO Tools e Save Tools já vêm no app.

| Módulo | O que você pode fazer | Acesso |
|---|---|---|
| Trophy Tools | Edite seus projetos TRP, ícones e traduções. Configurações binárias assinadas são somente para leitura. | Arquivos |
| Downloads e atualizações | Importe links e listas autorizadas, organize a fila e consulte atualizações de jogos. Servidores antigos podem estar indisponíveis. | Arquivos e rede |
| Arquivos e Servidor PKG | Mova arquivos entre dois painéis e compartilhe pacotes selecionados em uma rede local confiável. Pare o servidor ao terminar. | Arquivos e rede |
| Central de backups | Crie backups completos ou incrementais e confira as alterações antes de restaurar. Guarde a base junto com os incrementos. | Arquivos |
| Editor de temas | Edite imagens, reconstrua temas P3T e crie pacotes de instalação. | Arquivos |

[Gerenciar módulos](https://github.com/rorati/celldroidkit-modules/blob/main/README.pt-BR.md)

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

## Licença e aviso

Distribuído sob a licença **[GNU General Public License v3.0](LICENSE)**.

O **CellDroidKit** é um projeto independente de código aberto criado para o ecossistema da comunidade [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD) e não possui afiliação, patrocínio ou endosso de fabricantes de hardware ou detentores de marcas proprietárias.
