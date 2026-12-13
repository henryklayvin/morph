# Segurança

## Como relatar uma falha

**Não abra uma issue pública.** Use o relato privado do GitHub: na aba
[Security](https://github.com/henryklayvin/morph/security), botão **Report a vulnerability**. Só o responsável pelo
projeto vê o relato, e a conversa continua ali até a correção ser publicada.

Ajuda muito incluir:

- versão ou commit, sistema operacional e JDK;
- o que acontece e o que deveria acontecer;
- os passos ou um arquivo que reproduza o problema. Se o arquivo tiver dados pessoais, troque-os antes ou descreva-o
  em vez de enviá-lo.

Não há prazo de resposta garantido: o projeto tem um único responsável. Quem relatar recebe crédito no aviso de
correção, se quiser.

## O que conta como falha de segurança

Qualquer coisa que quebre as promessas descritas em [docs/seguranca.md](docs/seguranca.md), por exemplo:

- um arquivo, nome ou metadado sair do computador, ou uma conexão ser aberta para fora;
- uma página ou outro programa conseguir usar o Morph Local sem o link exibido no terminal;
- cópias temporárias ficarem legíveis por outra conta ou sobreviverem ao processo;
- um arquivo fazer o Morph ler, gravar ou sobrescrever algo fora do que foi pedido;
- um arquivo fazer o Morph travar ou consumir memória sem limite, apesar dos limites configurados.

Os riscos já conhecidos e aceitos estão em [docs/seguranca.md](docs/seguranca.md#riscos-residuais).

## Versões

Ainda não há versão publicada. Correções entram na branch `main`.

## In English

Please do not open a public issue. Report privately through GitHub: Security tab, **Report a vulnerability**.
