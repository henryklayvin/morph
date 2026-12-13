# 0014. Política de dependências

**Situação:** aceita

## Decisão

- Versões exatas e iguais para todos: `dependencyConvergence` no Maven, `package-lock.json` e versões fixas no npm.
- Salvo correção de segurança, adotar versões publicadas há pelo menos 14 dias. Por isso Javalin 7.2.4 e não 7.3.0, e
  Jackson 3.2.4 e não 3.3.0, lançadas na semana deste registro.
- Toda dependência tem motivo escrito no `pom.xml` ou em um ADR, e licença declarada no descritor do Provider.
- Bytecode acima de Java 21 e Spring são recusados pelo Enforcer.
- Ações de CI são fixadas por commit; a distribuição do Maven tem SHA-256 conferido.

## Situação atual

37 bibliotecas Java e 96 pacotes npm (apenas 3 chegam ao navegador: `react`, `react-dom` e `scheduler`) consultados na
base OSV em 2026-11-25: nenhuma vulnerabilidade conhecida.

Desde 2026-12-12 a consulta é automática (`scripts/osv-check.mjs`), antecipada da Fase 6 pela revisão de segurança.
O CI a executa a cada push e toda segunda-feira, e reprova se houver vulnerabilidade conhecida em qualquer dependência,
Java ou npm, direta ou transitiva, de produção ou de teste. Uma exceção exige o identificador e o motivo escritos no
próprio roteiro. Na primeira execução: 47 pacotes Java (os 37 de produção mais os de teste) e 96 npm, nenhuma
vulnerabilidade conhecida.

## Por que não há Mockito, AssertJ, ESLint ou biblioteca de componentes

Não fizeram falta. Testes usam Providers e servidores reais; a interface tem quatro componentes.
