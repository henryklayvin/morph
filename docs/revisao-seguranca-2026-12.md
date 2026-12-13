# Revisão de segurança de 2026-12-12

Objetivo: procurar, antes do isolamento por processo e de novos formatos, falhas no que já existe. As promessas
avaliadas são as de [seguranca.md](seguranca.md).

## Escopo e método

- **Leitura do código** do que recebe dados de fora: o Morph Local (controle de acesso, envios, conversões, respostas),
  nomes de arquivo, entrega dos resultados, área temporária, leitura de PNG, JPEG e PDF, lançadores e o processo de
  dependências.
- **Sondagem do Morph Local em execução** com requisições hostis: caminhos com `..` codificado, byte nulo, Host e
  Origin falsos, `TRACE`, preflight de outra origem, cabeçalho de 100 KB, `Content-Length` mentiroso, nomes de
  arquivo com caminho e dispositivo, JSON malformado, ids de outra sessão.
- **Arquivos hostis**: metadados XMP com entidades externas (XXE) e PDF com referências externas.
- **Toda correção tem teste**, e cada teste foi confirmado reprovando com a proteção desfeita.

## Resultado

Nenhuma falha permitia que arquivos saíssem do computador. As falhas encontradas, por gravidade:

| # | Achado | Gravidade | Situação | Prova |
|---|---|---|---|---|
| 1 | O Morph Local usava **um só token para todas as janelas**. Quem resgatasse um link antes do navegador, lendo-o da lista de processos (o link é passado ao navegador como argumento), ficava com a sessão da pessoa; só ids aleatórios separavam o intruso dos arquivos | média | corrigido: um token por janela, que só enxerga os próprios envios e conversões; número de sessões limitado | `LocalServerTest.eachLinkOpensASessionThatSeesOnlyItsOwnFiles` |
| 2 | **Vulnerabilidades em dependências** eram consultadas à mão, uma vez | média | corrigido: consulta automática à base OSV a cada push e toda semana | `scripts/osv-check.mjs`, workflow `Dependencies` |
| 3 | **Não havia canal privado** para relatar falhas | média | parcial: [SECURITY.md](../SECURITY.md) escrito; falta ligar o relato privado no GitHub | — |
| 4 | **Lançador `morph.cmd`**: um argumento com aspas, passado por outro programa mesmo sem shell, executa comandos ("BatBadBut") | baixa | documentado, sem correção (veja abaixo) | reproduzido com Python `subprocess` |
| 5 | **Páginas de erro do Jetty** (caminho ambíguo, cabeçalho grande, Host ausente) saíam em HTML sem CSP nem proteção contra enquadramento | baixa | corrigido: texto puro com os mesmos cabeçalhos | `LocalServerTest.requestsRefusedByJettyGetTheSameProtection`; o cabeçalho grande segue o mesmo caminho, mas não é testado automaticamente (veja o comentário do teste) |
| 6 | **Cópias `.morph-*.part`** de uma entrega interrompida por queda ficavam para sempre na pasta de destino | baixa | corrigido: a próxima entrega na mesma pasta apaga as abandonadas | `MorphEngineTest.stagedCopiesAbandonedByADeadProcessAreErasedAtTheNextDelivery` |
| 7 | **Nomes de dispositivo do Windows** incompletos: `COM0`, `LPT0`, `COM¹` a `COM³`, `CONIN$`, `CONOUT$` e `con .png` passavam | baixa | corrigido | `FileNamesTest.neverProducesAWindowsDeviceName` |
| 8 | **Área temporária no Windows**: um envio removido enquanto era convertido deixava de contar no limite, embora continuasse no disco | baixa | corrigido: o espaço volta só quando o arquivo some | `UploadStoreTest.spaceIsReturnedOnlyWhenTheBytesAreReallyGone` |

Sem falha, e agora com teste de regressão:

- **XXE e referências externas.** JPEG e PNG com XMP que aponta para um arquivo local e para a rede, e um PDF com a
  mesma armadilha mais ação de abertura, link para documento remoto, imagem e fonte "hospedadas" em URLs. Nenhuma
  conversão consultou DNS, abriu conexão ou leu o arquivo citado. Um parser XML permissivo, lendo o mesmo XMP, cai nas
  duas armadilhas, o que prova que o teste detectaria a falha (`HostileContentTest`).

## O que a sondagem confirmou

| Tentativa | Resposta |
|---|---|
| `/..%2f..%2fMETA-INF/MANIFEST.MF`, `/%2e%2e/...`, `//etc/passwd`, `/morph-web/index.html` | 404 ou 400; nada do class path é servido |
| `Host: evil.example`, `Host: 127.0.0.1:porta.` | 403 e 400 |
| `Origin: null`, preflight de outra origem | 403, sem cabeçalhos CORS |
| API sem token, código já usado | 401 |
| `TRACE` | 404 |
| Cabeçalho de 100 KB | 431 |
| `X-Morph-Filename: ../../..\x/CON.png` | aceito como `_CON.png`, gravado com nome aleatório |
| `Content-Length: 1` com 8 bytes | só 1 byte lido; recusado como formato desconhecido |

## Lançador do Windows

Todo arquivo `.cmd`, inclusive o `morph.cmd` e o `mvnw.cmd`, é interpretado pelo `cmd.exe`, mesmo quando outro programa
o chama com uma lista de argumentos e sem shell. As regras de aspas do `cmd.exe` não são as dos demais programas, e
nenhuma forma de escrever o lançador fecha a brecha por completo. Reprodução, com Python:

```python
subprocess.run([r"bin\morph.cmd", "formats", 'foto" & echo pwned> pwned.txt & ".png'])  # cria pwned.txt
```

O alcance é limitado: o Windows não permite aspas em nomes de arquivo, então o argumento hostil precisa vir de outra
fonte, como uma opção `-O` ou um nome de saída montado a partir de dados de terceiros. A pessoa que digita o comando
no terminal não corre esse risco.

**Recomendação para quem chama o Morph a partir de outro programa no Windows:** chamar o `java` diretamente, com lista
de argumentos:

```python
subprocess.run([java, "--enable-native-access=ALL-UNNAMED", "-cp", rf"{morph}\lib\*",
                "io.github.henryklayvin.morph.cli.Main", "convert", arquivo, "--to", "webp"])
```

A correção definitiva é um executável nativo no lugar do `.cmd`, que depende da assinatura de código discutida no
[ADR 0012](adr/0012-distribuicao.md).

## O que continua em aberto

- **Isolamento por processo** ([ADR 0009](adr/0009-execucao-e-isolamento.md)): um arquivo que prenda um decodificador
  em laço infinito ou estoure a memória ainda afeta o processo inteiro. É a próxima etapa recomendada e pré-requisito
  de LibreOffice e FFmpeg.
- Ligar o relato privado de vulnerabilidades no GitHub (configuração do repositório, ação do responsável).
- Riscos residuais atualizados em [seguranca.md](seguranca.md#riscos-residuais).
