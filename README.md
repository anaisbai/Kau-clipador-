# Cold Clipador

Estrutura inicial do aplicativo Android nativo em Kotlin.

Estado: projeto iniciado; captura real, buffer circular, mixagem de áudio e bolha flutuante ainda precisam ser implementados e testados. Não distribuir como versão pronta.

Opções planejadas: 480p, 720p, 1080p, 2K; clipes de 30 s, 60 s, 2 min e 5 min; áudio interno, microfone e combinação; gravação manual; publicação na galeria.

Limitações: MediaProjection exige consentimento do usuário por sessão. Áudio interno depende do Android e do app capturado. Resoluções altas dependem do encoder do aparelho. Compilar com JDK 17 e Android Gradle Plugin.
