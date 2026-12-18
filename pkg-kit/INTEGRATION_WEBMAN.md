# Integração do `:pkg-kit` no app webMAN MOD

O `:pkg-kit` é uma biblioteca Android enxuta (sem Compose, Material, DataStore nem UI) que
expõe o motor do **PKG Studio** por uma fachada única, `dev.celldroid.pkgkit.PkgKit`, com
funções `suspend` e `Flow`. Com ela o app pode **criar, inspecionar, verificar, extrair,
converter, aplicar patch e comparar Pacotes PKG** direto no aparelho.

Compatibilidade: AGP `8.7.3`, Kotlin `2.0.21`, `compileSdk 35`, `minSdk 26`, JVM `17`,
Coroutines `1.9.0`.

Dependências transitivas:

- `:core-pkg` (Kotlin/JVM puro), exposto como `api`.
- `:native-crypto` (motor C11 com JNI, ABIs `arm64-v8a`, `armeabi-v7a` e `x86_64`), usado
  internamente. Se a biblioteca nativa não carregar, o kit passa sozinho para o motor JVM.

---

## 1. Importação

### Opção A (recomendada): composite build com `includeBuild`

No `settings.gradle.kts` do `webman-android`:

```kotlin
includeBuild("../pkg-studio-android") {
    dependencySubstitution {
        substitute(module("com.pkgstudio:pkg-kit")).using(project(":pkg-kit"))
        substitute(module("com.pkgstudio:core-pkg")).using(project(":core-pkg"))
        substitute(module("com.pkgstudio:native-crypto")).using(project(":native-crypto"))
    }
}
```

No `app/build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.pkgstudio:pkg-kit:1.0.0")
}
```

As alterações feitas no PKG Studio entram no próximo build do app, sem precisar publicar nada.

### Opção B: `mavenLocal()`

Publique uma vez a partir de `pkg-studio-android/`:

```bash
./gradlew :core-pkg:publishToMavenLocal :native-crypto:publishToMavenLocal :pkg-kit:publishToMavenLocal
```

No `settings.gradle.kts` do app:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        mavenLocal()
    }
}
```

No módulo:

```kotlin
implementation("com.pkgstudio:pkg-kit:1.0.0")
```

---

## 2. Instância única

```kotlin
// Ex.: no contêiner de dependências do app (Application ou Hilt/Koin).
val pkgKit = PkgKit(PkgKitConfig(threads = 4))

// Rótulo pronto para a tela de Sobre ou de Diagnóstico:
// ex.: "Nativo (C11 · ARMv8 HW) · 4 threads".
val motor = pkgKit.engineInfo().displayLabel
```

A instância pode ser usada por várias corrotinas ao mesmo tempo. Toda operação já roda em
`Dispatchers.IO`.

---

## 3. Criar um PKG a partir de uma pasta

```kotlin
class CriarPkgViewModel(private val kit: PkgKit) : ViewModel() {
    val progresso = MutableStateFlow(0f)
    private var tarefa: Job? = null

    fun empacotar(pasta: File, saida: File) {
        tarefa = viewModelScope.launch {
            try {
                val resultado = kit.packFolder(
                    sourceDir = pasta,
                    outputFile = saida,
                    options = PackOptions(contentId = "UP0001-ABCD12345_00-0000000000000000"),
                ) { progresso.value = it.fraction }
                // resultado.outputFiles: um arquivo, ou as partes .66600, .66601... se dividido
            } catch (e: CancellationException) {
                throw e // a saída parcial já foi apagada
            } catch (e: Exception) {
                // erro de validação ou de E/S, com mensagem em pt-BR
            }
        }
    }

    fun cancelar() {
        tarefa?.cancel()
    }
}
```

---

## 4. Criar um PKG direto de arquivos, sem pasta temporária

### Caminho Customizado (HD interno)

```kotlin
val config = "modo=rapido\n".toByteArray()
kit.packPreset(
    PkgKitPreset.CustomHddPath(
        entries = listOf(
            PkgVirtualEntry.FromBytes("dev_hdd0/tmp/meuapp/config.txt", config),
            PkgVirtualEntry.FromFile("dev_hdd0/tmp/meuapp/dados.bin", arquivoSelecionado),
        ),
        mode = PkgKitMode.DEBUG_STANDARD, // Modo Padrão (CFW/HEN)
    ),
    outputFile = File(cacheDir, "instalador.pkg"),
)
```

### Instalador de temas

```kotlin
kit.packPreset(
    PkgKitPreset.ThemeInstaller(
        themeFiles = listOf(temaA, temaB), // instalados em dev_hdd0/theme/
        mode = PkgKitMode.FINALIZED_HAN,   // Modo Finalizado (HAN/HEN)
    ),
    outputFile = File(cacheDir, "temas.pkg"),
)
```

### Aplicativo no Perfil Padrão

O `PARAM.SFO` e o Content ID são gerados automaticamente:

```kotlin
kit.packPreset(
    PkgKitPreset.StandardHomebrew(
        title = "Meu Utilitário",
        titleId = "UTIL00001",
        appVer = "01.00",
        icon0 = iconeFile,
        pic1 = fundoFile,
        extraFiles = listOf(PkgVirtualEntry.FromFile("USRDIR/EBOOT.BIN", ebootFile)),
    ),
    outputFile = File(cacheDir, "utilitario.pkg"),
)
```

Pastas pais ausentes são criadas automaticamente, e a ordem dos itens é determinística, a
mesma de uma pasta equivalente. `SELF`/`EDAT` são detectados pela assinatura do arquivo.

---

## 5. Patch rápido de `PARAM.SFO` e `ICON0.PNG`

O patch roda em streaming, sem extrair o pacote. Os demais itens são copiados direto do
original:

```kotlin
val sfo = kit.inspect(pkg).sfo!!.withString("TITLE", "Novo título")
kit.patchPackage(
    sourceFile = pkg,
    outputFile = File(pkg.parentFile, "patch.pkg"),
    replacements = listOf(
        PkgVirtualEntry.FromBytes("PARAM.SFO", SfoWriter.write(sfo)),
        PkgVirtualEntry.FromFile("ICON0.PNG", novoIcone),
    ),
    removals = setOf("USRDIR/log.txt"),
    mode = null, // null mantém o modo; PkgKitMode.* converte
)

// Para conferir o que mudou: comparação estrutural, sem ler os dados internos.
val diff = kit.diff(pkg, File(pkg.parentFile, "patch.pkg"))
```

---

## 6. Estimativa (dry-run) e divisão FAT32 automática

```kotlin
val entradas = listOf(PkgVirtualEntry.FromFile("dev_hdd0/video/filme.mp4", video))
val opcoes = PackOptions(contentId = PkgKitPreset.DEFAULT_CUSTOM_CONTENT_ID)

val plano = kit.planEntries(entradas, opcoes) // não escreve nada
if (!plano.isValid) {
    mostrarErros(plano.errors.map { it.message })
    return
}
// plano.estimatedTotalSize é o tamanho exato do .pkg.
// Compare com o espaço livre antes de começar.
val resultado = kit.packEntries(
    entradas,
    File(destino, "video.pkg"),
    opcoes.copy(splitFat32 = plano.shouldSplitFat32), // acima de 4 GiB: .66600, .66601...
)
```

Para receitas prontas, use `kit.planPreset(preset)`.

---

## 7. Acompanhar pelo `Flow`, com cancelamento

```kotlin
val job = viewModelScope.launch {
    kit.packPresetFlow(preset, saida).collect { evento ->
        when (evento) {
            is PkgKitEvent.Progress -> progresso.value = evento.progress.fraction
            is PkgKitEvent.Completed -> concluido(evento.result)
            is PkgKitEvent.Failed -> erro(evento.error.message)
            PkgKitEvent.Cancelled -> cancelado()
        }
    }
}
// job.cancel() interrompe a operação e apaga os arquivos parciais.
```

O progresso nunca trava o trabalho. Se a coleta atrasar, eventos intermediários são
descartados, mas o evento final sempre chega.

---

## 8. Outras operações

| Operação | Chamada |
|---|---|
| Inspeção O(1) (cabeçalho, itens, `PARAM.SFO`, ícones) | `kit.inspect(file)` |
| Verificação de integridade, com assinatura HAN | `kit.verify(file)` |
| Extração completa ou seletiva | `kit.unpack(file, outDir, selectedPaths)` |
| Conversão entre Modo Padrão e Modo Finalizado | `kit.resign(src, out, PkgKitMode.FINALIZED_HAN)` |
| Dividir e juntar partes FAT32 | `kit.splitFat32(file)`, `kit.joinFat32(parts, dest)` |
| Lote, com progresso agregado | `kit.batchPack(tarefas)`, `kit.batchResign(...)`, `kit.batchVerify(...)` |
| `PARAM.SFO` seguro (temporário + `.bak`) | `kit.readSfo(f)`, `kit.writeSfoAtomic(f, doc)` |
| Content ID | `kit.generateContentId("ABCD12345")`, `kit.validateContentId(id)` |

---

## 9. Boas práticas

- Grave as saídas em `cacheDir`/`filesDir`, ou em pastas obtidas pelo seletor do sistema.
  Para caminhos de cartão FAT32, use `splitFat32 = true` sempre que
  `plano.shouldSplitFat32` for verdadeiro.
- Os textos de erro já vêm em pt-BR e não citam marcas. Podem ser mostrados direto na interface.
- Use **Console**, **Pacote PKG**, **Modo Padrão (CFW/HEN)** e **Modo Finalizado (HAN/HEN)**
  nos rótulos da interface. Os caminhos internos (`dev_hdd0/...`) ficam restritos ao código.
