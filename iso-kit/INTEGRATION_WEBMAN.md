# `:iso-kit` — Integração Futura no `webman-android`

Módulo Android puro (sem UI), sob licença `GPL-3.0-or-later`, projetado no mesmo padrão reativo e cooperativo do `:pkg-kit` para ser reutilizado diretamente pelo cliente `webman-android` sem arrastar telas Compose nem lógica do SDK.

## Dependências Gradle

```kotlin
dependencies {
    implementation(project(":iso-kit")) // inclui transitivamente api(project(":core-pkg"))
    implementation(project(":native-crypto")) // aceleração C11 ARMv8 AES/SHA1 nas 3 ABIs
}
```

Quando integrado ao repositório irmão `webman-android`, o `:iso-kit` (junto com `:core-pkg` e `:native-crypto`) pode ser incluído via `includeBuild` / módulos compostos ou publicado localmente em Maven Local.

## API Pública (`dev.celldroid.isokit`)

- **`IsoKit(config: IsoKit.Config = IsoKit.Config())`**: fachada principal com métodos `suspend` e versões reativas `*Flow` (`channelFlow`, buffer `64` com `DROP_OLDEST` e limpeza automática de arquivos/pastas parciais ao cancelar):
  - `inspect(isoFile, key16 = null)` / `inspect(source: SeekableByteSource, key16 = null)` / `inspectFlow(...)`: inspeção $O(1)$ (`PARAM.SFO`, `ICON0.PNG`, `PIC1.PNG`, ID do disco, região de setores, partes FAT32, árvore completa de arquivos).
  - `buildFromFolder(sourceDir, outputFile, splitFat32 = false, ...)` / `buildToSink(sourceDir, outputSink, ...)` / `*Flow`: geração limpa ECMA-119 + Joliet Level 3 a partir de pasta validada (`PS3_GAME/PARAM.SFO`, etc.), com divisão FAT32 `.iso.0`, `.iso.1`, ...
  - `extract(isoFile, outDir, key16 = null, ...)` / `extractToTarget(source, target: ExtractionTarget, ...)` / `*Flow`: extração completa ou seletiva em streaming, compatível com SAF / USB OTG via `ExtractionTarget`.
  - `split(isoFile, outputBase, maxPartBytes)` / `splitSource(source, sourceName, outputSink)` / `join(parts, outFile)` / `joinSources(parts, outputSink)`: divisão e junção `.iso.0`, `.iso.1`, ...
  - `patchMinVersion(isoFile, targetVersion)` / `patchMinVersionToSink(source, outputSink, targetVersion)`: ajusta `PS3_SYSTEM_VER` (`03.5500`, `04.2100`, etc.) preservando o layout `PARAM.SFO`.
  - `encrypt(source, sink, key16)` / `decrypt(source, sink, key16)` (e atalhos com `File`): cifra/decifra setores AES-128-CBC (IV = LBA big-endian) respeitando a tabela de regiões do setor 0, reutilizando `pkg_aes128_cbc_sectors` em C11 ARMv8 AES / x86 AES-NI / C11 portátil.

## Política Estrita de Chaves Externas

O `:iso-kit` **não embute** nenhuma chave proprietária, chave mestra/D1, banco de chaves nem download automático de chaves. Operações com imagens criptografadas exigem exclusivamente uma chave de 16 bytes (ou arquivo `.dkey` de 16 bytes crus / 32 caracteres hexadecimais) fornecida externamente pelo usuário através de `IsoKeyParser`.
