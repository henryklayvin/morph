# Segurança e privacidade

## O que o Morph promete

1. Nenhum arquivo, nome ou metadado sai do computador.
2. Nenhuma conexão é aberta para fora. O Morph Local aceita conexões apenas de `127.0.0.1`.
3. Não há contas, telemetria, verificação de atualização nem logs.
4. Cópias temporárias são privadas e apagadas, inclusive depois de uma queda.
5. O arquivo original nunca é alterado e nada é sobrescrito sem pedido explícito.

## Como cada promessa é verificada

| Camada | Prova | Onde |
|---|---|---|
| Código do Morph | nenhuma classe pode referenciar APIs que abrem conexões | `ArchitectureTest.nothingOpensConnections` |
| JVM, incluindo bibliotecas | Flight Recorder lista todo socket durante conversões, no Morph e em cada processo de conversão: nenhum na CLI, só loopback no Local | `LocalProcessingTest` |
| DNS | resolvedor substituído nos testes, também nos processos de conversão; nenhuma consulta é feita | `DnsRecorder` |
| Sistema operacional | Linux sem interface de rede: todas as conversões nas duas entradas e zero tentativas de saída no kernel | `scripts/offline-check.mjs`, no CI |
| Processo de conversão | no Linux e no macOS, uma tentativa de conexão a partir dele não chega; sem o bloqueio, chega | `NetworkSandboxTest` |
| Navegador | toda requisição da página foi para o próprio Morph; sete formas de envio bloqueadas pela CSP | `web/e2e/local.mjs` |
| Arquivos | área temporária vazia após sucesso, falha, cancelamento, Ctrl+C e, na execução seguinte, após morte do processo | `WorkspacesTest`, `MorphEngineTest`, `InterruptionTest` |
| Metadados | EXIF, comentários e dados após a imagem não chegam ao resultado | `ImageProviderTest`, `PdfProviderTest` |
| Referências dentro dos arquivos | XMP com entidades externas (XXE) em JPEG, PNG e PDF; ações, links, imagem e fonte remotas em PDF: nenhuma consulta DNS, conexão ou leitura do arquivo citado | `HostileContentTest` |
| Dependências | nenhuma vulnerabilidade conhecida na base OSV, Java e npm, diretas e transitivas | `scripts/osv-check.mjs`, no CI e semanal |

Cada instrumento tem um controle positivo: o teste também prova que ele detectaria o problema.

## Modelo de ameaças

| Ameaça | Defesa |
|---|---|
| Arquivo malicioso (bomba, truncado, corrompido) | limites lidos do cabeçalho antes de alocar; decodificadores Java; testes com arquivos danificados |
| Arquivo que trava, esgota a memória ou derruba o decodificador | cada conversão num processo próprio, morto no tempo limite e com memória limitada pelo sistema; o Morph continua |
| Código que tome o controle de um conversor e tente enviar dados | o processo de conversão nasce sem rede no Linux e no macOS |
| Extensão mentirosa | detecção por conteúdo |
| Nome de arquivo hostil | `FileNames`: separadores, controle, `:` do NTFS, nomes de dispositivo do Windows (inclusive `COM¹`, `CONIN$` e `con .png`), inversão de texto Unicode |
| Sobrescrita e corrida de arquivos | reserva exclusiva e troca atômica |
| Site malicioso contra o Morph Local | Host, Origin, Fetch Metadata, token em cabeçalho, sem CORS, tipos de conteúdo que exigem preflight |
| DNS rebinding | lista fixa de Host |
| Outra conta da mesma máquina | código de uso único; um token por janela, que só enxerga os próprios arquivos; diretórios exclusivos |
| Arquivo que aponta para fora de si (XXE, links, recursos remotos) | metadados ignorados na leitura; PDFBox não segue referências externas |
| Página embutida em outra | `frame-ancestors 'none'` e `X-Frame-Options` |
| Resultado convertido executado na origem do Morph | sempre download de bytes opacos |
| Disco cheio por envios | limite por arquivo e total, contado nos bytes recebidos e liberado só quando o arquivo some |
| Requisição recusada pelo próprio Jetty | resposta em texto puro com os mesmos cabeçalhos de segurança |
| Cadeia de suprimentos | versões fixas, quarentena de 14 dias, CI fixado por commit, OSV automático ([ADR 0014](adr/0014-dependencias.md)) |

## Riscos residuais

- **No Windows, e no Ubuntu sem permissão para namespaces, o processo de conversão ainda tem rede.** No Linux e no
  macOS ele nasce sem rede ([ADR 0016](adr/0016-processos-sem-rede.md)). Onde isso não é possível, a garantia vem do
  código e dos testes, que observam também esses processos. O `morph doctor` mostra qual é o caso.
- **Morte do processo durante a entrega** (queda, `kill -9`, falta de energia) pode deixar na pasta de destino arquivos
  `.morph-<uuid>.part` com o resultado, apagados pela próxima entrega na mesma pasta depois de uma hora parados, e
  arquivos vazios com o nome reservado, que ficam. Com Ctrl+C, o Morph espera até 5 segundos pela entrega em andamento.
- **Lançador `morph.cmd` no Windows.** Todo arquivo `.cmd` passa pelo `cmd.exe`, mesmo quando outro programa o chama sem
  shell. Um argumento com aspas vindo de terceiros pode executar comandos (classe conhecida como "BatBadBut";
  reproduzido na revisão de 2026-12-12). Nomes de arquivo do Windows não podem conter aspas, o que reduz o alcance.
  Programas que repassam dados de terceiros ao Morph devem chamar o `java` diretamente, como mostra o
  [relatório da revisão](revisao-seguranca-2026-12.md#lançador-do-windows).
- **Quem resgatar um link antes do navegador** (lido da lista de processos, por exemplo) abre uma sessão vazia: não vê
  os arquivos da pessoa, mas pode encerrar o Morph Local e ocupar a área temporária.
- O Morph Local não limita a quantidade de conversões guardadas; cada uma respeita o limite de saída, e tudo é apagado
  ao encerrar ou após uma hora sem uso.
- **libwebp** é código nativo. Roda no processo de conversão e recebe apenas pixels, nunca arquivos.
- Imagens usadas como máscara ou padrão dentro de um PDF não passam pelo limite prévio de pixels.
- O tamanho da saída é conferido após a gravação; um arquivo patológico pode ocupar disco temporariamente.
- Programas na mesma conta podem ler o que a pessoa pode ler. Fora de alcance.
- Apagar não é destruição forense: o sistema de arquivos pode reter blocos.

## Relatar uma falha

Veja [SECURITY.md](../SECURITY.md): relato privado pelo GitHub, nunca em issue pública.
