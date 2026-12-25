package com.tomato.restaurant;

import com.tomato.exception.ApiException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/dishes/images")
public class DishImageController {

    private final DishImageRepository imageRepository;

    public DishImageController(DishImageRepository imageRepository) {
        this.imageRepository = imageRepository;
    }

    @GetMapping("/{imageId}")
    public ResponseEntity<byte[]> getImage(@PathVariable UUID imageId) {
        DishImage image = imageRepository.findById(imageId.toString())
                .orElseThrow(() -> ApiException.notFound("DISH_IMAGE_NOT_FOUND", "Dish image not found"));

        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.getContentType()))
                .cacheControl(CacheControl.maxAge(365, TimeUnit.DAYS).cachePublic().immutable())
                .body(image.getImageData());
    }
}
