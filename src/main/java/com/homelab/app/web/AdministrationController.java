package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Administration des profils, de leurs droits et de leur attribution (GLOBAL:ADMINISTRATION lecture / écriture). */
@Tag(name = "Administration", description = "Profils, droits, utilisateurs, rétention et limites de productions")
@RestController
@RequestMapping("/api/v1/admin")
public class AdministrationController {

    public record ProfilRequete(String code, String libelle, String description) {
    }

    public record DroitsRequete(List<String> droits) {
    }

    public record DuplicationRequete(String code, String libelle) {
    }

    public record AttributionRequete(List<String> profils) {
    }

    private final AdministrationService service;
    private final AppAuth auth;

    public AdministrationController(AdministrationService service, AppAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    private void lecture() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.READ);
    }

    private void ecriture() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
    }

    @GetMapping("/droits")
    public List<AdministrationService.GroupeDroits> droits() {
        lecture();
        return service.catalogueDesDroits();
    }

    @GetMapping("/profils")
    public List<AdministrationService.ProfilVue> profils() {
        lecture();
        return service.profils();
    }

    @GetMapping("/profils/{id}")
    public AdministrationService.ProfilVue profil(@PathVariable Long id) {
        lecture();
        return service.profil(id);
    }

    @PostMapping("/profils")
    @ResponseStatus(HttpStatus.CREATED)
    public AdministrationService.ProfilVue creer(@RequestBody ProfilRequete r) {
        ecriture();
        return service.creer(r.code(), r.libelle(), r.description());
    }

    @PutMapping("/profils/{id}")
    public AdministrationService.ProfilVue modifier(@PathVariable Long id, @RequestBody ProfilRequete r) {
        ecriture();
        return service.modifier(id, r.libelle(), r.description());
    }

    @DeleteMapping("/profils/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void supprimer(@PathVariable Long id) {
        ecriture();
        service.supprimer(id);
    }

    @PutMapping("/profils/{id}/droits")
    public AdministrationService.ProfilVue droits(@PathVariable Long id, @RequestBody DroitsRequete r) {
        ecriture();
        return service.definirDroits(id, r.droits());
    }

    @PostMapping("/profils/{id}/dupliquer")
    @ResponseStatus(HttpStatus.CREATED)
    public AdministrationService.ProfilVue dupliquer(@PathVariable Long id, @RequestBody DuplicationRequete r) {
        ecriture();
        return service.dupliquer(id, r.code(), r.libelle());
    }

    @GetMapping("/utilisateurs")
    public List<AdministrationService.UtilisateurVue> utilisateurs() {
        lecture();
        return service.utilisateurs();
    }

    @PutMapping("/utilisateurs/{id}/profils")
    public AdministrationService.UtilisateurVue profilsDeLUtilisateur(@PathVariable Long id,
                                                                    @RequestBody AttributionRequete r) {
        ecriture();
        return service.definirProfils(id, r.profils());
    }
}
