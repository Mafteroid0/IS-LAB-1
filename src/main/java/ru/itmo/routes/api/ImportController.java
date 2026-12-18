package ru.itmo.routes.api;

import jakarta.validation.constraints.Positive;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import ru.itmo.routes.dto.Views.ImportView;
import ru.itmo.routes.error.InvalidInputException;
import ru.itmo.routes.security.Roles;
import ru.itmo.routes.service.ImportService;
import ru.itmo.routes.storage.ImportStorage.StoredFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping(path = "/api/imports", produces = MediaType.APPLICATION_JSON_VALUE)
@Validated
public class ImportController {
    private final ImportService imports;

    public ImportController(ImportService imports) {
        this.imports = imports;
    }

    /** Обычный пользователь видит только свои операции импорта, администратор — все. */
    @GetMapping
    public List<ImportView> history(Authentication current, @RequestParam(required = false) Long before) {
        if (before != null && before < 1) throw new InvalidInputException("Некорректный ID операции");
        return imports.history(current.getName(), Roles.isAdmin(current), before == null ? Long.MAX_VALUE : before);
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImportView> upload(@RequestParam("file") MultipartFile file, Authentication current)
            throws IOException {
        return ResponseEntity.status(201).body(
                imports.run(current.getName(), file.getOriginalFilename(), file.getBytes()));
    }

    /** Скачивание исходного файла успешного импорта из MinIO с учётом прав доступа к истории. */
    @GetMapping("/{id}/file")
    public ResponseEntity<byte[]> download(@PathVariable @Positive long id, Authentication current) {
        StoredFile file = imports.download(id, current.getName(), Roles.isAdmin(current));
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(file.fileName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(file.content());
    }
}
