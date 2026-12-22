# Cold Clipador

Aplicativo Android nativo em Kotlin. Projeto em desenvolvimento.

## O que já existe no código

- Captura de tela básica usando MediaProjection e encoder AVC por Surface.
- Seleção do encoder AVC com verificação prévia de suporte à resolução, FPS e bitrate solicitados.
- Finalização do MP4 condicionada ao recebimento de EOS do encoder e à finalização do muxer.
- Publicação do vídeo finalizado na galeria em `Movies/ColdClipador`.
- Configurações de resolução (480p, 720p, 1080p e 2K), 30/60 FPS e bitrate.
- Modelos de configuração, estado de sessão e índice de segmentos finalizados com proteção durante exportação.
- Testes unitários para validação de configuração, transições de estado e lógica de retenção/cobertura temporal.
- GitHub Actions executa testes unitários, Android Lint e builds Debug e Release. Os APKs são publicados como artefatos separados.

## O que ainda NÃO está concluído

A captura atual é uma primeira etapa e não equivale ao gravador completo solicitado.

- Áudio interno e microfone ainda não estão conectados ao pipeline.
- Não existe captura contínua em segmentos MP4 para formar o buffer retroativo.
- Os clipes retroativos de 30 s, 60 s, 2 min e 5 min ainda não são exportados.
- Pausa e retomada reais da gravação manual ainda não estão ligadas ao serviço.
- A bolinha flutuante com controles ainda não está implementada.
- Limite/gestão de até 100 clipes ainda não está integrado ao fluxo de gravação.
- Não há validação física de desempenho, sincronização de áudio ou ausência de microcortes no Moto G20.

O índice de segmentos é apenas uma estrutura de suporte: ele não grava nem monta segmentos MP4 por conta própria. Da mesma forma, a existência de uma tarefa de build Release não comprova que os recursos do gravador estejam completos.

## Limitações Android

- MediaProjection exige consentimento do usuário para iniciar cada sessão de captura, conforme as regras da versão Android.
- Áudio interno depende das políticas de captura do Android e do aplicativo em primeiro plano; nem todo áudio de todos os aplicativos pode ser capturado.
- Resolução, FPS e bitrate dependem das capacidades reais do encoder e da carga do dispositivo.
- Uma compilação CI bem-sucedida verifica compilação/testes automatizados, não substitui testes no aparelho físico.
