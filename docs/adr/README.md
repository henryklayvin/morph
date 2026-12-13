# Registros de decisões arquiteturais

Uma decisão por arquivo. Uma decisão aceita não é reescrita: se mudar, um novo ADR a substitui e aponta para ela.

| ADR | Decisão | Situação |
|---|---|---|
| [0001](0001-java-21-maven.md) | Java 21, Maven multimódulo, sem Spring e sem JPMS | Aceita |
| [0002](0002-modulos.md) | Módulos e direção das dependências | Aceita |
| [0003](0003-providers.md) | Contrato de Provider e descoberta | Aceita |
| [0004](0004-planejamento.md) | Plano de um único passo e cardinalidade explícita | Aceita |
| [0005](0005-verificacao.md) | Verificação obrigatória e entrega atômica | Aceita |
| [0006](0006-imagens-e-webp.md) | Imagens: decodificação na JVM, libwebp só para gravar | Aceita |
| [0007](0007-pdf.md) | PDF com PDFBox em modo estrito | Aceita |
| [0008](0008-morph-local.md) | Morph Local: Javalin, loopback e autenticação | Aceita |
| [0009](0009-execucao-e-isolamento.md) | Execução no processo agora, isolamento antes da Fase 5 | Aceita; pendência resolvida pela 0015 |
| [0010](0010-interface-web.md) | Uma interface, backends intercambiáveis, contrato fixado em arquivo | Aceita |
| [0011](0011-temporarios-e-logs.md) | Arquivos temporários privados e ausência de logs | Aceita |
| [0012](0012-distribuicao.md) | Distribuição: jlink, jpackage e assinatura | Proposta |
| [0013](0013-licenca-e-identidade.md) | Licença Apache-2.0 e identificadores `io.github.henryklayvin.morph` | Aceita |
| [0014](0014-dependencias.md) | Política de dependências | Aceita |
| [0015](0015-isolamento-por-processo.md) | Cada conversão em um processo próprio | Aceita |
| [0016](0016-processos-sem-rede.md) | Processos de conversão sem rede | Aceita |
