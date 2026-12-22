# Cold Clipador

Aplicativo Android nativo em Kotlin. Projeto em desenvolvimento.

## Estado atual

- Estrutura Android e configuração Gradle criadas.
- Tela inicial salva as preferências de resolução, duração, áudio e limite de clipes.
- Modelo de configuração valida as opções e calcula dimensões horizontais preservando a proporção da tela.
- Máquina de estados separa o modo de clipe retroativo do modo manual e impede alterações de configuração durante uma sessão.
- Índice de segmentos finalizados implementado com retenção limitada e proteção de arquivos durante exportações.
- Testes unitários adicionados para estados de captura, dimensões e retenção de segmentos.
- GitHub Actions compila o APK de depuração e executa os testes unitários.

## Ainda não implementado

A captura real da tela com MediaProjection/MediaCodec, o gravador de áudio, a criação e muxagem dos segmentos MP4, a exportação para a galeria, a bolha flutuante e os controles funcionais de gravação ainda não estão implementados. Portanto, o app atual **não grava vídeos e não deve ser tratado como versão pronta**.

## Opções planejadas

- Resolução: 480p, 720p, 1080p e 2K.
- Clipe retroativo: 30 s, 60 s, 2 min e 5 min.
- Áudio interno, microfone ou ambos.
- Gravação manual com pausa e retomada.
- Até 100 clipes salvos, conforme configuração.

## Limitações Android

- MediaProjection exige consentimento do usuário para iniciar a captura.
- Áudio interno depende das políticas de captura do Android e do aplicativo em primeiro plano.
- Resoluções, FPS e bitrate dependem das capacidades reais do encoder do dispositivo.
- O serviço em primeiro plano e a bolha exigem permissões e tratamento de ciclo de vida apropriados.
