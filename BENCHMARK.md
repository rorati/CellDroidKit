# Laboratório de desempenho no aparelho

Na tela **Tarefas e Ajustes**, escolha uma suíte ou use um dos comandos abaixo. Aguarde o fim de cada execução antes de iniciar outra. O aplicativo ignora novas solicitações enquanto uma suíte está na fila ou em andamento.

```sh
adb shell am start -n dev.celldroid.kit/.MainActivity --es bench_suite quick
adb shell am start -n dev.celldroid.kit/.MainActivity --es bench_suite full
adb shell am start -n dev.celldroid.kit/.MainActivity --es bench_suite sweep
```

- **Rápido** verifica, extrai e reempacota os pacotes reais. Também mede 32 MB sequenciais e 500 arquivos pequenos.
- **Completo** inclui os dois modos de empacotamento, a conversão por fluxo, o armazenamento compartilhado quando disponível, 64 MB sequenciais, 2.000 arquivos e a comparação das quatro políticas em 32 MB e 1.000 arquivos.
- **Varredura HW** usa dados sintéticos para comparar limites de CPU com a referência JVM, blocos de 1 a 8 MB e paralelismo de E/S. As recomendações não alteram as preferências do app.

O laboratório procura arquivos individuais com extensão `.pkg` sem distinção de maiúsculas, diretamente em `/sdcard/pkgS` e `/sdcard/Android/data/dev.celldroid.kit/files/bench_pkgs/`. Para incluir outra pasta, acrescente `--es bench_pkg_dir /sdcard/Download` ao comando. Apenas arquivos legíveis entram na lista. O acesso às pastas compartilhadas depende das permissões do aplicativo. Sem pacotes disponíveis, as cargas sintéticas continuam funcionando.

Os originais são lidos por ordem crescente de tamanho e identificados por número. As etapas dependentes compartilham temporariamente a extração ou o pacote gerado. Reserve espaço para a pasta extraída e uma cópia empacotada do maior arquivo.

## Acompanhamento e resultados

```sh
adb logcat -s PkgBench
adb shell cat /sdcard/Android/data/dev.celldroid.kit/files/benchmarks/status.json
adb shell cat /sdcard/Android/data/dev.celldroid.kit/files/benchmarks/latest.json
```

O arquivo `status.json` contém `state` (`running`, `completed`, `cancelled` ou `failed`), `suite`, `completedCases`, `totalCases`, `currentCaseName`, `latestResults` (até três casos recentes), `reportFilePath` e `errorMessage`. Um caso pode falhar sem interromper a suíte. Confira o campo `error` de cada resultado mesmo quando o estado for `completed`.

A cada conclusão, o app grava o mesmo relatório em `latest.json` e `report_<timestamp>.json` na pasta de resultados. O sufixo é o instante de gravação em milissegundos desde a época Unix. Uma execução cancelada mantém o relatório anterior.

| Grupo | Campos do relatório |
| --- | --- |
| Execução | `timestampIso`, `suite`, `totalDurationMs`, `results`, `recommendations` |
| Sistema | `deviceModel`, `androidApi`, `abi`, `buildType`, `engineName`, `hardwareAcceleration` |
| Hardware | `cpuCores`, `performanceCores`, `efficiencyCores`, `maxFreqKhz`, `totalRamMb` |

| Grupo | Campos de cada item de `results` e `latestResults` |
| --- | --- |
| Caso | `id`, `name`, `category`, `storageKind`, `operation`, `policy` |
| Velocidade e CPU | `bytesProcessed`, `durationMs`, `throughputMbPerSec`, `cpuTimeMs`, `cpuEfficiencyMbPerCpuSec`, `avgActiveCores` |
| Memória | `rssBeforeKb`, `rssAfterKb`, `nativeHeapAfterKb`, `availableMemBeforeMb`, `availableMemAfterMb`, `pooledDirectBytesBefore`, `pooledDirectBytesAfter` |
| Temperatura | `batteryTempBeforeC`, `batteryTempAfterC`, `thermalBefore`, `thermalAfter` |
| Perfil aplicado | `profileSummary`, `chunkSizeBytes`, `bufferCount`, `cryptoThreads`, `smallIoThreads` |
| Integridade | `verifiedValid` (nulo quando não houve verificação), `error` (nulo em caso de sucesso) |

## Como interpretar

A contagem usa 1 MB = 1.048.576 bytes. A duração total inclui preparação, verificações auxiliares e limpeza. A velocidade de cada operação exclui essas etapas. O tempo de CPU soma o trabalho de todas as tarefas do processo. A eficiência divide o volume pelo tempo de CPU, e os núcleos médios correspondem à razão entre o tempo de CPU e o tempo decorrido. Quando o relógio de CPU não registra avanço, ambos são gravados como zero.

A temperatura em graus é a da bateria e pode estar indisponível. O nível térmico vem do sistema. As amostras de memória são instantâneas e não indicam o pico de alocação. O RSS vale zero quando não pode ser consultado.

Antes de cada carga de comparação de políticas (inclusive Econômico) e de cada tamanho de bloco na varredura, o laboratório libera os buffers ociosos. As etapas de uma mesma carga podem reutilizá-los. O campo `pooledDirectBytesBefore` mostra o que ficou no pool. O RSS e o heap nativo podem demorar a cair, pois a recuperação física da memória depende do sistema.

A comparação de armazenamento usa a média das razões de velocidade entre pares equivalentes. Para a CPU, entre os perfis que alcançaram pelo menos 95% da maior velocidade medida em cada modo, o laboratório recomenda o de maior eficiência. Blocos e paralelismo de E/S são comparados por operação. Os casos com erro ficam fora dos cálculos. Repita a medição em condições térmicas semelhantes antes de mudar as preferências.
