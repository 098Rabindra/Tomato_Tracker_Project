package com.tomato.docs;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OpenApiController {

    private static final String OPENAPI_SPEC = """
            {
              "openapi": "3.1.0",
              "info": {
                "title": "Tomato Live — Dispatch & Tracking API",
                "version": "1.0.0",
                "description": "High-concurrency food delivery order lifecycle, signed payment webhooks, Redis GEO rider location ingestion, async race-safe dispatch, real-time SSE tracking with live ETA, and grounded AI support."
              },
              "servers": [
                { "url": "/", "description": "Current server" }
              ],
              "components": {
                "securitySchemes": {
                  "bearerAuth": {
                    "type": "http",
                    "scheme": "bearer",
                    "bearerFormat": "JWT"
                  }
                }
              },
              "paths": {
                "/api/auth/register": {
                  "post": {
                    "tags": ["Auth"],
                    "summary": "Register a customer, restaurant, or rider",
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["fullName", "email", "password", "role"],
                            "properties": {
                              "fullName": { "type": "string" },
                              "email": { "type": "string", "format": "email" },
                              "password": { "type": "string", "minLength": 6 },
                              "role": { "type": "string", "enum": ["CUSTOMER", "RESTAURANT", "RIDER"] },
                              "phone": { "type": "string", "description": "10-digit phone (required for RIDER)" },
                              "lat": { "type": "number" },
                              "lng": { "type": "number" }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "201": { "description": "Registered and JWT returned" }, "409": { "description": "Email already registered" } }
                  }
                },
                "/api/auth/login": {
                  "post": {
                    "tags": ["Auth"],
                    "summary": "Login and obtain JWT token",
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["email", "password"],
                            "properties": {
                              "email": { "type": "string", "format": "email" },
                              "password": { "type": "string" }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "JWT token returned" }, "401": { "description": "Invalid credentials" } }
                  }
                },
                "/api/orders": {
                  "post": {
                    "tags": ["Orders"],
                    "summary": "Create order (idempotent via Idempotency-Key header)",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "Idempotency-Key", "in": "header", "required": false, "schema": { "type": "string" } }
                    ],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["restaurantId", "total"],
                            "properties": {
                              "restaurantId": { "type": "integer" },
                              "total": { "type": "number", "minimum": 0.01 },
                              "dropoffLat": { "type": "number" },
                              "dropoffLng": { "type": "number" },
                              "itemsSummary": { "type": "string" },
                              "notes": { "type": "string" }
                            }
                          }
                        }
                      }
                    },
                    "responses": {
                      "201": { "description": "Order created" },
                      "200": { "description": "Idempotent replay returned existing order" },
                      "400": { "description": "Validation error" }
                    }
                  },
                  "get": {
                    "tags": ["Orders"],
                    "summary": "List orders scoped to caller role",
                    "security": [{ "bearerAuth": [] }],
                    "responses": { "200": { "description": "Orders list" } }
                  }
                },
                "/api/orders/{id}": {
                  "get": {
                    "tags": ["Orders"],
                    "summary": "Get order by ID (includes id, status, total)",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "responses": { "200": { "description": "Order JSON" }, "403": { "description": "Forbidden" }, "404": { "description": "Not found" } }
                  }
                },
                "/api/orders/{id}/status": {
                  "post": {
                    "tags": ["Orders"],
                    "summary": "Transition order status (PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED or CANCELLED)",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["status"],
                            "properties": {
                              "status": { "type": "string", "enum": ["ACCEPTED", "READY", "PICKED_UP", "DELIVERED", "CANCELLED"] },
                              "reason": { "type": "string" }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "Updated order" }, "409": { "description": "Illegal transition or payment required" } }
                  }
                },
                "/api/orders/{id}/events": {
                  "get": {
                    "tags": ["Orders"],
                    "summary": "Get audit timeline events for an order",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "responses": { "200": { "description": "Chronological audit events" } }
                  }
                },
                "/api/orders/{id}/track": {
                  "get": {
                    "tags": ["Tracking"],
                    "summary": "Subscribe to real-time SSE tracking stream (events: snapshot, status, payment, rider_assigned, location)",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } },
                      { "name": "token", "in": "query", "required": false, "schema": { "type": "string" }, "description": "Optional JWT query param for browser EventSource" }
                    ],
                    "responses": { "200": { "description": "text/event-stream SSE feed with live rider location and ETA" } }
                  }
                },
                "/api/riders/{id}/location": {
                  "post": {
                    "tags": ["Riders"],
                    "summary": "Ingest rider GPS ping (every ~5s). Riders silent >60s go offline.",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "properties": {
                              "lat": { "type": "number" },
                              "lng": { "type": "number" },
                              "latitude": { "type": "number" },
                              "longitude": { "type": "number" }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "Location stored and pushed to tracking subscribers" } }
                  }
                },
                "/api/riders/{id}/offers": {
                  "get": {
                    "tags": ["Dispatch"],
                    "summary": "List pending unexpired offers for a rider",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "responses": { "200": { "description": "Pending offers payload with offer_id and order_id entries" } }
                  }
                },
                "/api/riders/{id}/offers/{offerId}/accept": {
                  "post": {
                    "tags": ["Dispatch"],
                    "summary": "Atomically accept a dispatch offer (strictly enforces single assignment and rider capacity)",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } },
                      { "name": "offerId", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "responses": {
                      "200": { "description": "Offer accepted and order assigned" },
                      "409": { "description": "Offer expired, already assigned, or rider at capacity" }
                    }
                  }
                },
                "/api/riders/{id}/offers/{offerId}/reject": {
                  "post": {
                    "tags": ["Dispatch"],
                    "summary": "Reject offer and immediately dispatch to next nearest rider",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "id", "in": "path", "required": true, "schema": { "type": "integer" } },
                      { "name": "offerId", "in": "path", "required": true, "schema": { "type": "integer" } }
                    ],
                    "responses": { "200": { "description": "Offer rejected" } }
                  }
                },
                "/api/riders/nearby": {
                  "get": {
                    "tags": ["Riders"],
                    "summary": "Find nearby online available riders sorted by distance",
                    "security": [{ "bearerAuth": [] }],
                    "parameters": [
                      { "name": "lat", "in": "query", "required": true, "schema": { "type": "number" } },
                      { "name": "lng", "in": "query", "required": true, "schema": { "type": "number" } },
                      { "name": "radiusKm", "in": "query", "required": false, "schema": { "type": "number", "default": 5 } }
                    ],
                    "responses": { "200": { "description": "Nearby riders" } }
                  }
                },
                "/api/payments/webhook": {
                  "post": {
                    "tags": ["Payments"],
                    "summary": "Signed payment provider webhook (HMAC-SHA256 X-Signature, replay window, idempotent)",
                    "parameters": [
                      { "name": "X-Signature", "in": "header", "required": true, "schema": { "type": "string", "example": "t=1700000000,v1=..." } }
                    ],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["id", "type", "data"],
                            "properties": {
                              "id": { "type": "string" },
                              "type": { "type": "string", "enum": ["payment.succeeded", "payment.failed"] },
                              "data": {
                                "type": "object",
                                "required": ["order_id", "amount"],
                                "properties": {
                                  "order_id": { "type": "integer" },
                                  "amount": { "type": "number" }
                                }
                              }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "Processed or duplicate (idempotent)" }, "401": { "description": "Invalid or expired signature" } }
                  }
                },
                "/api/support/ask": {
                  "post": {
                    "tags": ["AI Support"],
                    "summary": "Grounded AI support answering order status and delay questions via tool calls",
                    "security": [{ "bearerAuth": [] }],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "required": ["order_id", "question"],
                            "properties": {
                              "order_id": { "type": "integer" },
                              "question": { "type": "string" }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "Grounded answer with delay_reason and tool_calls trace" } }
                  }
                },
                "/api/support/delays": {
                  "get": {
                    "tags": ["AI Support"],
                    "summary": "Ops delay reason classification breakdown across active orders (ADMIN)",
                    "security": [{ "bearerAuth": [] }],
                    "responses": { "200": { "description": "Delay breakdown" } }
                  }
                },
                "/api/eval/actors": {
                  "post": {
                    "tags": ["Eval Hook"],
                    "summary": "Seed riders, restaurants, and customers near coordinates (gated by EVAL_ENABLED=true)",
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "properties": {
                              "riders": { "type": "integer" },
                              "restaurants": { "type": "integer" },
                              "customers": { "type": "integer" },
                              "rider_capacity": { "type": "integer", "default": 2 },
                              "near": {
                                "type": "object",
                                "properties": {
                                  "lat": { "type": "number" },
                                  "lng": { "type": "number" }
                                }
                              }
                            }
                          }
                        }
                      }
                    },
                    "responses": { "200": { "description": "Seeded actor IDs and JWT tokens" }, "404": { "description": "Disabled" } }
                  }
                },
                "/api/admin/metrics": {
                  "get": {
                    "tags": ["Admin"],
                    "summary": "Live dispatch, surge, location store, and SSE subscriber metrics",
                    "security": [{ "bearerAuth": [] }],
                    "responses": { "200": { "description": "Metrics snapshot" } }
                  }
                }
              }
            }
            """;

    private static final String DOCS_HTML = """
            <!DOCTYPE html>
            <html lang="en">
            <head>
              <meta charset="UTF-8" />
              <meta name="viewport" content="width=device-width, initial-scale=1.0" />
              <title>Tomato Live API Docs</title>
              <link rel="stylesheet" href="https://unpkg.com/swagger-ui-dist@5/swagger-ui.css" />
              <style>
                body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; background: #fafafa; }
                .topbar-custom { background: #c0392b; color: #fff; padding: 14px 24px; display: flex; justify-content: space-between; align-items: center; }
                .topbar-custom a { color: #fdebd0; text-decoration: none; font-weight: 600; }
              </style>
            </head>
            <body>
              <div class="topbar-custom">
                <strong>Tomato Live — OpenAPI 3.1 Documentation</strong>
                <a href="/openapi.json" target="_blank">Raw OpenAPI JSON</a>
              </div>
              <div id="swagger-ui"></div>
              <script src="https://unpkg.com/swagger-ui-dist@5/swagger-ui-bundle.js"></script>
              <script>
                window.onload = () => {
                  if (window.SwaggerUIBundle) {
                    SwaggerUIBundle({ url: '/v3/api-docs', dom_id: '#swagger-ui', deepLinking: true });
                  } else {
                    document.getElementById('swagger-ui').innerHTML =
                      '<div style="padding:24px"><p>Swagger UI CDN unreachable. View raw OpenAPI spec at <a href="/v3/api-docs">/v3/api-docs</a>.</p></div>';
                  }
                };
              </script>
            </body>
            </html>
            """;

    @GetMapping(value = {"/v3/api-docs", "/openapi.json"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public String openApiJson() {
        return OPENAPI_SPEC;
    }

    @GetMapping(value = {"/docs", "/docs/"}, produces = MediaType.TEXT_HTML_VALUE)
    public String docsUi() {
        return DOCS_HTML;
    }
}
