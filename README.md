# Cold Clipador

Aplicativo Android nativo em Kotlin. O projeto está em desenvolvimento e ainda precisa de validação física no aparelho-alvo.

## Implementado no código

- Captura de tela com MediaProjection e encoder AVC por Surface.
- Seleção de encoder AVC com verificação de suporte à resolução, FPS e bitrate (faixa configurável de 4 a 100 Mbps).
- Captura AAC de áudio interno, microfone ou mistura dos dois sinais PCM.
- Permissão de áudio em tempo de execução e tipo de serviço em primeiro plano para microfone nas versões Android compatíveis.
- Gravação MP4 com trilhas de vídeo e áudio sincronizadas por timestamps monotônicos.
- Pausa e retomada da captura de vídeo e áudio.
- Buffer retroativo em segmentos MP4 de aproximadamente cinco segundos, com trilhas de vídeo e AAC.
- Exportação de janelas de 30 s, 60 s, 2 min e 5 min a partir dos segmentos finalizados.
- Bolinhas REC e CLIP circulares e arrastáveis: REC abre os controles manuais de pausa/parada; CLIP solicita o salvamento retroativo dos últimos 30 segundos e mostra confirmação verde.
- Publicação dos vídeos finalizados na galeria em `Movies/ColdClipador`.
- Lista e exclusão de vídeos do aplicativo, com limite de até 100 arquivos.
- Monitoramento da cadência dos quadros entregues pelo encoder.
- Testes unitários para configurações, buffer temporal e mistura PCM.
- GitHub Actions executa testes, Android Lint e builds Debug e Release.

## Pendências de validação e limitações conhecidas

- Ainda não houve teste físico no Moto G20 para comprovar captura interna, microfone e mistura simultânea.
- A sincronização A/V, pausas longas, reprodução dos MP4 exportados e ausência de microcortes precisam ser verificadas no aparelho.
- O monitor de FPS mede a saída do encoder; não mede diretamente o FPS do jogo ou todos os quadros perdidos pelo compositor Android.
- O desempenho em 1080p60 e 2K depende do encoder e da carga do jogo. A aprovação do encoder não garante fluidez.
- A exportação começa no quadro-chave anterior mais próximo para preservar a decodificação; por isso, a duração pode ficar um pouco maior que a janela pedida.
- A sessão de captura é autorizada e iniciada pelo botão da tela principal; a bolinha REC expõe os controles da gravação manual. As duas bolinhas são removidas quando o serviço termina.
- Não há garantia de captura de áudio interno de todos os jogos/aplicativos.

## Limitações Android

- MediaProjection exige consentimento do usuário para cada sessão de captura.
- A captura de áudio interno depende da política de captura do aplicativo em primeiro plano. Alguns jogos podem bloquear ou não disponibilizar o áudio.
- O microfone exige permissão `RECORD_AUDIO`; em versões Android recentes, a gravação usa o tipo de serviço em primeiro plano correspondente.
- Resolução, FPS e bitrate dependem das capacidades reais do encoder e da carga do dispositivo.
- Uma compilação CI bem-sucedida verifica compilação, lint e testes automatizados; não substitui testes no aparelho físico.
