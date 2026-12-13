# 0015. Cada conversão em um processo próprio

**Situação:** aceita. Resolve a pendência da [ADR 0009](0009-execucao-e-isolamento.md), exceto a rede (abaixo).

## Contexto

A JVM não mata threads. Um arquivo que prenda um decodificador em laço infinito ocupava um trabalhador até o fim do
processo, e no Morph Local isso só se resolvia reiniciando. Falta de memória ou uma falha no código nativo do libwebp
derrubavam o Morph inteiro. LibreOffice e FFmpeg, da Fase 5, multiplicam esse risco.

## Decisão

Na CLI e no Morph Local, a etapa de **execução** de cada conversão roda numa JVM filha, criada para ela e descartada
ao fim. Inspeção, planejamento, validação e entrega continuam no processo do Morph.

| Aspecto | Como fica |
|---|---|
| Início | `java` do mesmo runtime, mesmo class path, ponto de entrada `WorkerMain` |
| Memória | `-Xmx` = memória de trabalho da conversão + 256 MiB; ao esgotar, o filho termina (`-XX:+ExitOnOutOfMemoryError`) e a conversão falha com "memória insuficiente" |
| Tempo limite e cancelamento | o motor mata o filho e seus descendentes, e espera que terminem antes de apagar a pasta do trabalho |
| Ctrl+C | o gancho de encerramento cancela as conversões, o que mata os filhos |
| Morte do Morph | o filho percebe que a entrada padrão fechou e termina sozinho |
| Temporários de bibliotecas | `java.io.tmpdir` do filho é a pasta do trabalho, apagada no fim |
| Saídas padrão e de erro | descartadas: nada impresso pelo filho, pela JVM ou por bibliotecas é lido ou guardado |
| Verificação dos resultados | a releitura feita pelo Provider roda **no filho**, pois também decodifica bytes; o motor confere local, tamanho e assinatura do formato |

### Protocolo

O pedido vai pela entrada padrão do filho, que permanece aberta só para que ele perceba a morte do motor. As respostas
(progresso, avisos, resultados, fim, falha) são quadros binários anexados a `.morph-answers` na pasta do trabalho, que
o motor lê à medida que são escritos.

A saída padrão foi a primeira escolha e foi abandonada nos testes: a própria JVM escreve nela quando quer. O Flight
Recorder, por exemplo, anuncia a gravação ali mesmo com o log desligado.

O motor trata o filho como **não confiável**, porque ele acabou de ler um arquivo possivelmente hostil:

- cada quadro começa por um número fixo, e qualquer outro byte encerra a conversão;
- tamanhos, quantidades e textos são limitados, e caracteres de controle são removidos;
- o filho só informa **nomes** de arquivos; o motor recusa qualquer nome com separador e decide onde fica a pasta.

## Medições

Distribuição empacotada, Windows, JDK 21, mediana de três execuções:

| Conversão | No processo | Isolada |
|---|---|---|
| PNG para JPEG, um arquivo | 0,67 s | 0,9 a 1,4 s |
| PDF de 3 páginas para PNG, 150 dpi | 1,97 s | 1,92 s |
| 20 JPEG para WebP | 2,7 s | 3,7 a 5,9 s |

Cerca de 0,2 a 0,7 s por arquivo, o início de uma JVM. Nas conversões que já demoram, a diferença some.

## Consequências

- Uma falha num arquivo afeta só a conversão dele. O Morph Local deixa de precisar de reinício.
- O limite de memória passa a ser imposto pelo sistema operacional, não apenas estimado.
- Lotes grandes de arquivos pequenos ficam mais lentos.
- O runtime distribuído precisa conter `bin/java`. O `jpackage` remove os executáveis por padrão
  (`--strip-native-commands`), o que deve ser evitado na Fase 6. O `morph doctor` verifica isso, e na falta dele as
  conversões falham com mensagem clara, sem voltar a rodar no processo do Morph.
- Os testes de privacidade observam também os filhos: cada um grava seu próprio Flight Recorder e suas consultas DNS
  (`ChildObservation`), e os testes exigem que todas as conversões tenham sido vistas.
- Testes do motor e dos Providers continuam no processo, para serem rápidos. O isolamento é coberto por
  `IsolationTest`, com um filho que trava, esgota a memória, cai, corrompe o protocolo e aponta para fora da pasta.

## O que fica pendente

- **Rede no nível do sistema operacional.** O filho ainda poderia abrir conexões, se algum código o fizesse. As
  garantias atuais valem para ele também: nenhuma classe do Morph abre conexões, os testes observam os filhos e o CI
  roda as conversões num Linux sem rede. Antes de LibreOffice e FFmpeg, o filho deve nascer sem rede onde o sistema
  permitir (espaço de rede próprio no Linux, por exemplo).
- **Reaproveitar processos** para lotes grandes, ou reduzir o início da JVM com AppCDS, se o custo incomodar.
