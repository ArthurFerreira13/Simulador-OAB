@org.springframework.modulith.ApplicationModule(
        displayName = "Tutor IA",
        allowedDependencies = {
                "usuarios", "usuarios::dto",
                "questoes", "questoes::dto",
                "legislacao", "legislacao::dto", // <--- ADICIONADO AQUI
                "system"
        }
)
package com.exame.ordem.tutor;