package com.tomato.restaurant;

import com.tomato.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.awt.Graphics2D;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

@Component
public class DishImageStorage {

    private static final Logger log = LoggerFactory.getLogger(DishImageStorage.class);
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    private static final long MAX_PIXELS = 12_000_000L;

    private final Path uploadDirectory;

    public DishImageStorage(@Value("${app.uploads.dir:./uploads}") String uploadDirectory) {
        this.uploadDirectory = Path.of(uploadDirectory).toAbsolutePath().normalize();
    }

    public String store(MultipartFile image) {
        if (image == null || image.isEmpty()) {
            throw ApiException.badRequest("IMAGE_REQUIRED", "Choose an image to upload");
        }
        if (image.getSize() > MAX_BYTES) {
            throw ApiException.badRequest("IMAGE_TOO_LARGE", "Image must be 5 MB or smaller");
        }

        String contentType = image.getContentType();
        String format = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (!format.equals("image/jpeg") && !format.equals("image/png")) {
            throw ApiException.badRequest("INVALID_IMAGE_TYPE", "Only JPEG and PNG images are supported");
        }

        BufferedImage decoded;
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(image.getBytes()))) {
            if (input == null) {
                throw ApiException.badRequest("INVALID_IMAGE", "Image content is invalid or its dimensions are too large");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw ApiException.badRequest("INVALID_IMAGE", "Image content is invalid or its dimensions are too large");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                String actualFormat = reader.getFormatName().toLowerCase(Locale.ROOT);
                boolean correctFormat = format.equals("image/png")
                        ? actualFormat.equals("png")
                        : actualFormat.equals("jpeg") || actualFormat.equals("jpg");
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (!correctFormat || (long) width * height > MAX_PIXELS || width > 6000 || height > 6000) {
                    throw ApiException.badRequest("INVALID_IMAGE", "Image content is invalid or its dimensions are too large");
                }
                decoded = reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException ex) {
            throw ApiException.badRequest("INVALID_IMAGE", "Image content is invalid or its dimensions are too large");
        }

        try {
            String extension = format.equals("image/png") ? ".png" : ".jpg";
            String writerFormat = extension.equals(".png") ? "png" : "jpg";
            BufferedImage sanitized = decoded;
            if (writerFormat.equals("jpg") && decoded.getColorModel().hasAlpha()) {
                sanitized = new BufferedImage(decoded.getWidth(), decoded.getHeight(), BufferedImage.TYPE_INT_RGB);
                Graphics2D graphics = sanitized.createGraphics();
                try {
                    graphics.drawImage(decoded, 0, 0, null);
                } finally {
                    graphics.dispose();
                }
            }

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!ImageIO.write(sanitized, writerFormat, output)) {
                throw new IllegalStateException("No image encoder is available for " + writerFormat);
            }
            if (output.size() > MAX_BYTES) {
                throw ApiException.badRequest("IMAGE_TOO_LARGE", "Processed image must be 5 MB or smaller");
            }

            String filename = UUID.randomUUID() + extension;
            Files.createDirectories(uploadDirectory);
            Files.write(uploadDirectory.resolve(filename), output.toByteArray());
            return "/uploads/" + filename;
        } catch (IOException ex) {
            log.error("Could not store sanitized dish image", ex);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "IMAGE_STORAGE_FAILED", "Could not store dish image");
        }
    }
}
