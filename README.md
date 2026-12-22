# Cold Clipador

Aplicativo Android nativo em Kotlin. Projeto em desenvolvimento.

## Revisão técnica

- A configuração de resolução calcula dimensões horizontais pares preservando a proporção da tela.
- Foi adicionado um verificador que consulta os encoders AVC reais do aparelho e verifica resolução, FPS, alinhamento e bitrate antes de uma futura sessão de captura.
- O buffer indexa somente segmentos MP4 já finalizados, protege arquivos durante exportações e verifica lacunas entre timestamps de segmentos.
- A limpeza remove segmentos expirados sem apagar arquivos protegidos por uma exportação.
- Os testes unitários cobrem dimensões, estados de captura, retenção e detecção de lacunas.
- A automação executa testes unitários, Android Lint e compilação do APK de depuração.

## Estado atual — importante

O motor de gravação ainda **não está implementado**. O serviço não inicia MediaProjection nem MediaCodec; também não há gravação de áudio, muxagem de segmentos, exportação para a galeria ou bolha flutuante funcional.

Por isso, o verificador de encoder e o detector de lacunas são componentes de suporte: ainda não estão conectados a uma captura real. Não é possível afirmar que já não existem microcortes, nem garantir 60 FPS ou 2K no aparelho sem implementar e testar o pipeline no dispositivo.

## Opções planejadas

- Resolução: 480p, 720p, 1080p e 2K.
- Clipe retroativo: 30 s, 60 s, 2 min e 5 min.
- Áudio interno, microfone ou ambos.
- Gravação manual com pausa e retomada.
- Até 100 clipes salvos, conforme configuração.

## Limitações Android

- MediaProjection exige consentimento do usuário para iniciar a captura.
- Áudio interno depende das políticas de captura do Android e do aplicativo em primeiro plano.
- Resolução, FPS e bitrate dependem das capacidades do encoder e da carga do dispositivo.
