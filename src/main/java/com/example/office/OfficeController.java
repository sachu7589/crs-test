package com.example.office;

import java.util.List;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/offices")
public class OfficeController {

    private final OfficeRepository repository;

    public OfficeController(OfficeRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<Office> all() {
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public ResponseEntity<Office> one(@PathVariable Long id) {
        return repository.findById(id)
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public Office create(@RequestBody Office office) {
        return repository.save(office);
    }

    @PutMapping("/{id}")
    public ResponseEntity<Office> update(@PathVariable Long id, @RequestBody Office office) {
        return repository.findById(id).map(existing -> {
            existing.setOfficeName(office.getOfficeName());
            existing.setUsername(office.getUsername());
            existing.setPassword(office.getPassword());
            return ResponseEntity.ok(repository.save(existing));
        }).orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        if (!repository.existsById(id)) {
            return ResponseEntity.notFound().build();
        }
        repository.deleteById(id);
        return ResponseEntity.noContent().build();
    }
}
