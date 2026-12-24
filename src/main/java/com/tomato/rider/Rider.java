package com.tomato.rider;

import jakarta.persistence.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "riders", indexes = {
        @Index(name = "idx_riders_user_id", columnList = "userId"),
        @Index(name = "idx_riders_online_available", columnList = "online, available")
})
public class Rider {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    @Column(nullable = false)
    private String fullName;

    @Column(nullable = false, unique = true)
    private String phone;

    @Column(nullable = false)
    private boolean available = true;

    @Column(nullable = false)
    private boolean online = false;

    @Column(nullable = false)
    private Integer capacity = 2;

    @Column(nullable = false)
    private Integer activeOrderCount = 0;

    private Double latitude;

    private Double longitude;

    private LocalDateTime lastLocationUpdate;

    @Version
    private Long version;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getFullName() {
        return fullName;
    }

    public void setFullName(String fullName) {
        this.fullName = fullName;
    }

    public String getPhone() {
        return phone;
    }

    public void setPhone(String phone) {
        this.phone = phone;
    }

    public boolean isAvailable() {
        return available;
    }

    public void setAvailable(boolean available) {
        this.available = available;
    }

    public boolean isOnline() {
        return online;
    }

    public void setOnline(boolean online) {
        this.online = online;
    }

    public Integer getCapacity() {
        return capacity != null ? capacity : 2;
    }

    public void setCapacity(Integer capacity) {
        this.capacity = (capacity != null && capacity > 0) ? capacity : 2;
    }

    public Integer getActiveOrderCount() {
        return activeOrderCount != null ? activeOrderCount : 0;
    }

    public void setActiveOrderCount(Integer activeOrderCount) {
        this.activeOrderCount = activeOrderCount != null ? Math.max(0, activeOrderCount) : 0;
    }

    public boolean hasCapacity() {
        return getActiveOrderCount() < getCapacity();
    }

    public Double getLatitude() {
        return latitude;
    }

    public void setLatitude(Double latitude) {
        this.latitude = latitude;
    }

    public Double getLongitude() {
        return longitude;
    }

    public void setLongitude(Double longitude) {
        this.longitude = longitude;
    }

    public LocalDateTime getLastLocationUpdate() {
        return lastLocationUpdate;
    }

    public void setLastLocationUpdate(LocalDateTime lastLocationUpdate) {
        this.lastLocationUpdate = lastLocationUpdate;
    }

    public Long getVersion() {
        return version;
    }

    public void setVersion(Long version) {
        this.version = version;
    }
}
