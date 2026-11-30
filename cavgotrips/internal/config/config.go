package config

import (
	"os"
	"strconv"
	"time"
)

type Config struct {
	DatabaseURL       string
	Port              string
	Eureka            EurekaConfig
	VehicleServiceURL string
	// Add RabbitMQ config
	RabbitMQ          RabbitMQConfig
	Outbox            OutboxConfig
	StoreLogs         bool
	TripUpdateBaseURL string
	// Search configuration (Meilisearch-backed search, optional)
	Meilisearch    MeiliConfig
	SearchProvider string // auto (default) | sql | meili
	AdminAPIKey    string // used to gate /admin/* endpoints
}

type MeiliConfig struct {
	URL           string
	APIKey        string
	SearchTimeout time.Duration // per-request timeout for Meilisearch search calls
}

type OutboxConfig struct {
	Enabled      bool
	PollInterval time.Duration
	BatchSize    int
	MaxAttempts  int
	WorkerID     string
}

type EurekaConfig struct {
	ServerURL          string
	AppName            string
	InstanceID         string
	RegisterWithEureka bool
	PreferIPAddress    bool
}

// Add RabbitMQConfig struct
type RabbitMQConfig struct {
	Host             string
	User             string
	Password         string
	Queue            string
	Exchange         string
	SnapshotExchange string
}

func Load() *Config {
	return &Config{
		DatabaseURL: getEnv("DATABASE_URL", "host=localhost user=postgres password=postgres dbname=trip_service port=5432 sslmode=disable"),
		Port:        getEnv("PORT", "8080"),
		Eureka: EurekaConfig{
			ServerURL:          getEnv("EUREKA_SERVER_URL", "http://localhost:8761"),
			AppName:            getEnv("EUREKA_APP_NAME", "cavgotrips"),
			InstanceID:         getEnv("EUREKA_INSTANCE_ID", ""),
			RegisterWithEureka: getEnv("EUREKA_REGISTER", "true") == "true",
			PreferIPAddress:    getEnv("EUREKA_PREFER_IP", "true") == "true",
		},
		VehicleServiceURL: getEnv("VEHICLE_SERVICE_URL", "http://localhost:8060/internal/api/vehicles/"),
		RabbitMQ: RabbitMQConfig{
			Host:             getEnv("RABBITMQ_HOST", "localhost:5672"),
			User:             getEnv("RABBITMQ_USER", "admin"),
			Password:         getEnv("RABBITMQ_PASS", "admin"),
			Queue:            getEnv("RABBITMQ_QUEUE", "trips.queue"),
			Exchange:         getEnv("RABBITMQ_EXCHANGE", "bookings.fanout"),
			SnapshotExchange: getEnv("SNAPSHOT_EXCHANGE", "bookingservice.trip.snapshot"),
		},
		Outbox: OutboxConfig{
			Enabled:      getEnv("OUTBOX_ENABLED", "true") == "true",
			PollInterval: getEnvDuration("OUTBOX_POLL_INTERVAL", time.Second),
			BatchSize:    getEnvInt("OUTBOX_BATCH_SIZE", 100),
			MaxAttempts:  getEnvInt("OUTBOX_MAX_ATTEMPTS", 3),
			WorkerID:     outboxWorkerID(),
		},
		StoreLogs:         getEnv("STORE_LOGS", "false") == "true",
		TripUpdateBaseURL: getEnv("TRIP_UPDATE_BASE_URL", ""),
		Meilisearch: MeiliConfig{
			URL:           getEnv("MEILISEARCH_URL", "http://localhost:7700"),
			APIKey:        getEnv("MEILISEARCH_API_KEY", ""),
			SearchTimeout: getEnvDuration("MEILISEARCH_SEARCH_TIMEOUT", 15*time.Second),
		},
		SearchProvider: getEnv("SEARCH_PROVIDER", "auto"),
		AdminAPIKey:    getEnv("ADMIN_API_KEY", ""),
	}
}

func getEnv(key, defaultValue string) string {
	if value := os.Getenv(key); value != "" {
		return value
	}
	return defaultValue
}

func getEnvDuration(key string, defaultValue time.Duration) time.Duration {
	if value := os.Getenv(key); value != "" {
		if d, err := time.ParseDuration(value); err == nil && d > 0 {
			return d
		}
	}
	return defaultValue
}

func getEnvInt(key string, defaultValue int) int {
	if value := os.Getenv(key); value != "" {
		if parsed, err := strconv.Atoi(value); err == nil && parsed > 0 {
			return parsed
		}
	}
	return defaultValue
}

func outboxWorkerID() string {
	if configured := getEnv("OUTBOX_WORKER_ID", ""); configured != "" {
		return configured
	}
	if hostname, err := os.Hostname(); err == nil && hostname != "" {
		return hostname
	}
	return "cavgotrips"
}
