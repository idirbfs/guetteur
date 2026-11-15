package com.homelab.app.web;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonSerializer;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.homelab.app.domain.Job;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;

/**
 * Sérialiseur du {@code taskPayload} d'un job : rendu {@code null} sans {@code JOB:READ} sur l'application du job
 * (le payload peut contenir des jetons). Il agit uniquement à l'écriture JSON : aucune entité n'est modifiée, donc
 * rien ne peut être effacé en base, quelle que soit la transaction de l'appelant. Il couvre uniformément toute
 * réponse qui embarque un job (jobs, étapes, runs). Instancié par Spring (injection de {@link AppAuth}).
 */
public class PayloadJobSerializer extends JsonSerializer<String> {

    private final AppAuth auth;

    @Autowired
    public PayloadJobSerializer(AppAuth auth) {
        this.auth = auth;
    }

    @Override
    public void serialize(String valeur, JsonGenerator gen, SerializerProvider fournisseur) throws IOException {
        Object courant = gen.currentValue();
        if (courant instanceof Job job && !auth.possede(job.getApplication(), TypeDroit.JOB, ActionDroit.READ)) {
            gen.writeNull();
            return;
        }
        gen.writeString(valeur);
    }
}
