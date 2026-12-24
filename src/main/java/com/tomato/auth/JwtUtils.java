package com.tomato.auth;

import com.tomato.exception.ApiException;
import com.tomato.user.Role;
import org.springframework.security.oauth2.jwt.Jwt;

public final class JwtUtils {

    private JwtUtils() {
    }

    public static Long getUserId(Jwt jwt) {
        if (jwt == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "Authentication required");
        }
        Object claim = jwt.getClaim("userId");
        if (claim instanceof Number n) {
            return n.longValue();
        }
        if (claim instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException ignored) {
            }
        }
        throw ApiException.unauthorized("INVALID_TOKEN", "Token is missing valid userId claim");
    }

    public static Role getRole(Jwt jwt) {
        if (jwt == null) {
            throw ApiException.unauthorized("UNAUTHORIZED", "Authentication required");
        }
        Object claim = jwt.getClaim("role");
        if (claim == null) {
            throw ApiException.unauthorized("INVALID_TOKEN", "Token is missing role claim");
        }
        try {
            return Role.valueOf(claim.toString().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw ApiException.unauthorized("INVALID_TOKEN", "Invalid role claim in token");
        }
    }
}
