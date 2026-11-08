package com.homelab.app.web;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import java.util.List;

/** Enveloppe de réponse paginée : {items, page, size, total}. */
public record PageResponse<T>(List<T> items, int page, int size, long total) {

    public static final int TAILLE_PAR_DEFAUT = 50;
    public static final int TAILLE_MAX = 200;

    public static <T> PageResponse<T> of(Page<T> page) {
        return new PageResponse<>(page.getContent(), page.getNumber(), page.getSize(), page.getTotalElements());
    }

    /** Valide page >= 0 et size >= 1 (sinon 400), borne size à 200, défaut 50. */
    public static Pageable pageable(Integer page, Integer size) {
        return pageable(page, size, Sort.unsorted());
    }

    public static Pageable pageable(Integer page, Integer size, Sort sort) {
        int p = page == null ? 0 : page;
        int s = size == null ? TAILLE_PAR_DEFAUT : size;
        if (p < 0) {
            throw new IllegalArgumentException("page doit être >= 0");
        }
        if (s < 1) {
            throw new IllegalArgumentException("size doit être >= 1");
        }
        return PageRequest.of(p, Math.min(s, TAILLE_MAX), sort);
    }
}
