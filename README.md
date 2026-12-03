# Biome Painter (Fabric, Minecraft 26.3)

Comandos (OP):
- `/area pos1` / `/area pos2` — define os cantos (na sua posicao, ou com coordenadas)
- `/area pos` — mostra a selecao
- `/biome set <bioma>` — troca o bioma da area e gera a vegetacao do bioma (ex: `minecraft:dark_forest`)
- `/biome set <bioma> nofeatures` — troca so o bioma, sem gerar arvores

Requer Java 25, Fabric Loader 0.19.5+, Fabric API 0.160.5+26.3.

Build: o GitHub Actions gera o .jar em Actions > Build > Artifacts.

- `/biome atualizar` (ou `/biome update`) — mantem o bioma de cada lugar e gera de novo a vegetacao
  que ele tem na versao atual (ex: plantas novas do deserto).
