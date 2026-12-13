# 0016. Processos de conversão sem rede

**Situação:** aceita. Fecha a pendência de rede da [ADR 0015](0015-isolamento-por-processo.md) no Linux e no macOS.

## Contexto

Desde a ADR 0015, cada conversão roda num processo próprio. Nada no Morph abre conexões, e os testes observam também
esses processos, mas o sistema operacional ainda os deixava acessar a rede. Isso é aceitável para os decodificadores
Java de hoje. Não é para LibreOffice e FFmpeg, que sabem buscar recursos remotos (imagens de um DOCX, listas HLS).

## Decisão

Onde o sistema permite **sem privilégio de administrador**, o processo de conversão nasce sem rede. O comando do
bloqueio é posto antes do `java` e se substitui por ele, de modo que o processo que o Morph vigia e mata é o próprio
conversor.

| Sistema | Mecanismo | Efeito |
|---|---|---|
| Linux | `unshare --user --map-current-user --net` (ou `--map-root-user` no util-linux anterior a 2.38) | espaço de rede próprio, cuja única interface é um loopback desligado; o UID da pessoa é mantido |
| macOS | `sandbox-exec` com o perfil `(deny network*)` | o kernel nega qualquer socket |
| Windows | nenhum | veja abaixo |

A disponibilidade é testada uma vez por execução, rodando um programa inofensivo sob o bloqueio. Onde não há
bloqueio, o Morph continua funcionando e o `morph doctor` diz isso: as garantias anteriores, de código e de testes,
continuam valendo.

### Por que não no Windows

O mecanismo que cortaria a rede sem administrador é o AppContainer. Ele também impede o acesso aos arquivos da pessoa:
para converter, o Morph teria de alterar as permissões de cada arquivo de entrada e de cada pasta de destino, o que é
pior que o risco que se quer evitar. Regras de firewall por programa exigem administrador. Fica para quando houver
instalador (Fase 6), que roda com privilégio e pode criar uma regra para o `java` do runtime embutido.

### Ubuntu

O Ubuntu 23.10 e posteriores proíbem namespaces sem privilégio por padrão, por meio do AppArmor; Debian, Fedora e Arch
permitem. No Ubuntu o `morph doctor` informa "não bloqueada", e quem administra a máquina pode liberar com
`sysctl kernel.apparmor_restrict_unprivileged_userns=0` ou com um perfil do AppArmor para o `unshare`. O CI libera,
para que o bloqueio seja testado de fato.

## Como é verificado

`NetworkSandboxTest` põe um conversor para conectar a um servidor no loopback do próprio teste. Sem o bloqueio, a
conexão chega, o que prova que a tentativa é real. Com ele, nada chega. Outro teste confirma que um conversor travado
dentro do bloqueio ainda é morto no tempo limite. No Windows os dois são pulados, e `scripts/test-report.mjs` só
aceita esse pulo lá: no Linux e no macOS do CI, um bloqueio que deixe de funcionar reprova o build.

## Consequências

- No Linux e no macOS, código que tome o controle de um conversor não consegue enviar nada para fora.
- Antes de LibreOffice e FFmpeg, resta decidir se no Windows e no Ubuntu sem bloqueio esses conversores serão
  oferecidos mesmo assim, com aviso, ou só onde o bloqueio existir.
