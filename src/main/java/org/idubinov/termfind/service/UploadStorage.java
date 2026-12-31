package org.idubinov.termfind.service;

import org.idubinov.termfind.util.PdfTextExtractor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

@Component
public class UploadStorage {
    private final Path directory;

    public UploadStorage(@Value("${termfind.upload-dir}") String directory) {
        this.directory = Path.of(directory);
    }

    public Path allocate() throws IOException {
        return Files.createTempFile(Files.createDirectories(directory), "book-", ".pdf");
    }

    public void copy(InputStream input, Path destination) throws IOException {
        try (var output = Files.newOutputStream(destination)) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > PdfTextExtractor.MAX_BYTES) throw new IOException("PDF exceeds the file size limit");
                output.write(buffer, 0, read);
            }
        }
    }
}
