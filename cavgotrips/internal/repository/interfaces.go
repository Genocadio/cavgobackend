package repository

import (
	"cavgotrips/internal/models"
	"context"
	"time"

	"gorm.io/gorm"
)

type LocationRepository interface {
	Create(location *models.Location) error
	GetAll() ([]models.Location, error)
	GetAllPaginated(limit, offset int) ([]models.Location, int64, error)
	GetByID(id int64) (*models.Location, error)
	Search(searchTerm string) ([]models.Location, error)
	SearchPaginated(searchTerm string, limit, offset int) ([]models.Location, int64, error)
	ExistsByCustomName(customName string) (bool, error)
	ExistsByPlaceID(placeID string) (bool, error)
	ExistsByCode(code string) (bool, error)
	ExistsByLatLng(lat, lng float64) (bool, error)
	ValidateExists(id int64) error
	GenerateLocationCode(province, district string) (string, error)
	Update(location *models.Location) error
	Delete(id int64) error
}

type RouteRepository interface {
	Create(route *models.Route) error
	GetAll() ([]models.Route, error)
	GetAllPaginated(limit, offset int) ([]models.Route, int64, error)
	GetByID(id int64) (*models.Route, error)
	GetByIDWithWaypoints(id int64) (*models.Route, error)
	Update(route *models.Route) error
	Delete(id int64) error
	CheckUniqueness(route *models.Route) error
	SearchByOriginDestination(origin, destination string) ([]models.Route, error)
	SearchByOriginDestinationPaginated(origin, destination string, limit, offset int) ([]models.Route, int64, error)
	FilterByCityRoute(cityRoute *bool) ([]models.Route, error)
	FilterByCityRoutePaginated(cityRoute *bool, limit, offset int) ([]models.Route, int64, error)
	FilterByProvinces(originProvince, destinationProvince string) ([]models.Route, error)
	FilterByProvincesPaginated(originProvince, destinationProvince string, limit, offset int) ([]models.Route, int64, error)
	SearchAndFilter(origin, destination string, cityRoute *bool, originProvince, destinationProvince string) ([]models.Route, error)
	SearchAndFilterPaginated(origin, destination string, cityRoute *bool, originProvince, destinationProvince string, limit, offset int) ([]models.Route, int64, error)
	GetRoutesByPriceRange(minPrice, maxPrice float64) ([]models.Route, error)
	GetRoutesByPriceRangePaginated(minPrice, maxPrice float64, limit, offset int) ([]models.Route, int64, error)
	GetRoutesByDistanceRange(minDistance, maxDistance int) ([]models.Route, error)
	GetRoutesByDistanceRangePaginated(minDistance, maxDistance int, limit, offset int) ([]models.Route, int64, error)
	GetRouteStatistics() (map[string]interface{}, error)
}

type TripRepository interface {
	Create(trip *models.Trip) error
	CreateWaypoint(waypoint *models.TripWaypoint) error
	GetAll() ([]models.Trip, error)
	GetByID(id int64) (*models.Trip, error)
	GetByIDWithRelations(id int64) (*models.Trip, error)
	BackfillRemainingSeats() error
	UpdateProgress(id int64, updates map[string]interface{}) error
	UpdateWaypointProgress(waypointID int64, updates map[string]interface{}) error
	MarkWaypointPassed(waypointID int64, timestamp int64) error
	GetTripsByStatus(status string) ([]models.Trip, error)
	GetTripsByCarPlate(carPlate string) ([]models.Trip, error)
	GetTripsByFilters(origin, destination, company string) ([]models.Trip, error)
	GetTripsByFiltersPaginated(origin, destination, company string, limit, offset int) ([]models.Trip, int64, error)
	GetTripsByVehicleID(vehicleID int64) ([]models.Trip, error)
	GetTripsByVehicleIDPaginated(vehicleID int64, statuses []string, limit, offset int) ([]models.Trip, int64, error)
	GetLatestTripByVehicleID(vehicleID int64) (*models.Trip, error)
	GetTripsByDriverID(driverID int64) ([]models.Trip, error)
	GetTripsByDriverIDPaginated(driverID int64, statuses []string, limit, offset int) ([]models.Trip, int64, error)
	GetTripsByCityRoute(cityRoute bool) ([]models.Trip, error)
	GetTripsByFiltersWithCityRoute(origin, destination, company string, cityRoute bool, limit, offset int) ([]models.Trip, int64, error)
	GetTripsByCompanyID(companyID int64, driverID *int64, vehicleID *int64, fromDate *time.Time, afterTripID *int64, limit, offset int) ([]models.Trip, int64, error)
	GetAllTripsInternal(lastUpdateTime *time.Time, limit, offset int) ([]models.Trip, int64, error)
	GetDriverMetrics(driverID int64) (*models.DriverMetrics, error)
	Delete(id int64) error
}

type TripLogRepository interface {
	Create(log *models.TripLog) error
	CreateWaypointLog(log *models.TripWaypointLog) error
	GetByTripID(tripID int64) ([]models.TripLog, error)
	DeleteLogsByDateRange(startDate, endDate time.Time) error
}

// OutboxRepository owns the transactional outbox rows. InsertInTx must be
// called with the same *gorm.DB transaction as the domain writes.
type OutboxRepository interface {
	InsertInTx(tx *gorm.DB, event *models.OutboxEvent) error
	ClaimBatch(ctx context.Context, limit int, now time.Time, workerID string, maxAttempts int) ([]models.OutboxEvent, error)
	MarkPublished(ctx context.Context, eventID, workerID string, publishedAt time.Time) error
	MarkFailed(ctx context.Context, eventID, workerID string, availableAt time.Time, lastError string, dead bool) error
	ReleaseStaleClaims(ctx context.Context, workerID string, olderThan time.Time) error
}
