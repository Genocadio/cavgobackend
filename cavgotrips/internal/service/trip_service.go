package service

import (
	"cavgotrips/internal/models"
	"cavgotrips/internal/repository"
	"cavgotrips/internal/search"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"sort"
	"strconv"
	"sync"
	"time"
)

type TripService struct {
	tripRepo          repository.TripRepository
	routeRepo         repository.RouteRepository
	locationRepo      repository.LocationRepository
	vehicleServiceURL string
	rabbitMQService   *RabbitMQService // Add RabbitMQService
	sseService        *SSEService      // Add SSE service
	SessionService    *SessionService  // Add Session service
	tripLogService    *TripLogService  // Add TripLogService
	scheduler         *TripUpdateScheduler
	poster            *TripUpdatePoster
	search            *search.Manager
	batchQueues       map[int64][]models.Trip // Company ID -> queue of trips for batch updates
	batchQueueMu      sync.RWMutex
	tripExchange      string // Fanout exchange name for trip events
	writer            LifecycleWriter
}

func NewTripService(tripRepo repository.TripRepository, routeRepo repository.RouteRepository, locationRepo repository.LocationRepository, vehicleServiceURL string, rabbitMQService *RabbitMQService, sseService *SSEService, sessionService *SessionService, tripLogService *TripLogService, scheduler *TripUpdateScheduler, poster *TripUpdatePoster) *TripService {
	service := &TripService{
		tripRepo:          tripRepo,
		routeRepo:         routeRepo,
		locationRepo:      locationRepo,
		vehicleServiceURL: vehicleServiceURL,
		rabbitMQService:   rabbitMQService,
		sseService:        sseService,
		SessionService:    sessionService,
		tripLogService:    tripLogService,
		scheduler:         scheduler,
		poster:            poster,
		batchQueues:       make(map[int64][]models.Trip),
	}

	// Start batch processor if poster is available
	if poster != nil {
		go service.processBatchQueues()
	}

	return service
}

// setVehicleOccupied asynchronously flags the vehicle OCCUPIED (occupied=true)
// or AVAILABLE (occupied=false) in cavgomain via the internal /status endpoint.
// Fire-and-forget: trip flows must never fail because the status push failed.
func (s *TripService) setVehicleOccupied(vehicleID int64, occupied bool) {
	status := "AVAILABLE"
	if occupied {
		status = "OCCUPIED"
	}
	url := fmt.Sprintf("%s%d/status?status=%s", s.vehicleServiceURL, vehicleID, status)
	go func() {
		req, err := http.NewRequest(http.MethodPut, url, nil)
		if err != nil {
			log.Printf("[vehicleStatus] failed to build request for vehicle %d -> %s: %v", vehicleID, status, err)
			return
		}
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			log.Printf("[vehicleStatus] failed to set vehicle %d -> %s: %v", vehicleID, status, err)
			return
		}
		defer resp.Body.Close()
		log.Printf("[vehicleStatus] vehicle %d -> %s (HTTP %d)", vehicleID, status, resp.StatusCode)
	}()
}

// syncVehicleOccupancy recomputes whether the vehicle has any started trip
// (excluding excludeTripID) and pushes the matching operational status to
// cavgomain: OCCUPIED while at least one IN_PROGRESS trip remains, AVAILABLE
// otherwise. SCHEDULED (not yet started) trips do not affect vehicle state.
func (s *TripService) syncVehicleOccupancy(vehicleID int64, excludeTripID int64) {
	occupied := false
	trips, err := s.tripRepo.GetTripsByVehicleID(vehicleID)
	if err != nil {
		log.Printf("[vehicleStatus] failed to load trips for vehicle %d: %v", vehicleID, err)
		return
	}
	for _, t := range trips {
		if t.ID == excludeTripID {
			continue
		}
		if t.Status == "IN_PROGRESS" {
			occupied = true
			break
		}
	}
	s.setVehicleOccupied(vehicleID, occupied)
}

// syncOccupancyFromTransition keeps the vehicle's operational status in sync
// with a trip status transition. Only started (IN_PROGRESS) trips occupy a
// vehicle: entering IN_PROGRESS occupies it, and leaving IN_PROGRESS
// (completed/cancelled/deleted) releases it. A scheduled trip that is simply
// created or cancelled never changes the vehicle status.
func (s *TripService) syncOccupancyFromTransition(oldStatus, newStatus string, vehicleID, tripID int64) {
	switch {
	case newStatus == "IN_PROGRESS":
		s.setVehicleOccupied(vehicleID, true)
	case oldStatus == "IN_PROGRESS":
		s.syncVehicleOccupancy(vehicleID, tripID)
	}
}

// SetTripExchange sets the fanout exchange name for publishing trip events
func (s *TripService) SetTripExchange(exchangeName string) {
	s.tripExchange = exchangeName
}

// SetLifecycleWriter injects the transaction seam used by lifecycle writes.
// It must be configured before the service handles requests.
func (s *TripService) SetLifecycleWriter(writer LifecycleWriter) {
	s.writer = writer
}

func (s *TripService) withLifecycleWrite(fn func(tx TripWriteTx) error) error {
	if s.writer == nil {
		return errors.New("trip lifecycle writer is not configured")
	}
	return s.writer.Write(fn)
}

// lifecycleLogService returns a log service bound to the transaction's repo.
// Logging remains best-effort, but its writes share the domain transaction.
func (s *TripService) lifecycleLogService(tx TripWriteTx) *TripLogService {
	if s.tripLogService == nil || !s.tripLogService.enabled {
		return nil
	}
	return NewTripLogService(tx.Logs(), true)
}

// SetSearchManager provides the optional Meilisearch-backed search layer.
func (s *TripService) SetSearchManager(m *search.Manager) {
	s.search = m
}

// BackfillRemainingSeats sets remaining_seats to seats for existing trips where it is NULL
func (s *TripService) BackfillRemainingSeats() error {
	return s.tripRepo.BackfillRemainingSeats()
}

func (s *TripService) CreateTrip(request *models.CreateTripRequest) (*models.Trip, error) {
	// Validate request fields before proceeding
	if err := request.Validate(); err != nil {
		return nil, models.NewValidationError(err.Error())
	}
	// Get the route to copy waypoints
	route, err := s.routeRepo.GetByIDWithWaypoints(request.RouteID)
	if err != nil {
		return nil, models.NewValidationError("route not found")
	}

	// Fetch vehicle data from vehicle service
	vehicleURL := fmt.Sprintf("%s%d", s.vehicleServiceURL, request.VehicleID)
	fmt.Printf("[DEBUG] Vehicle service URL: %s\n", vehicleURL)
	resp, err := http.Get(vehicleURL)
	if err != nil {
		return nil, models.NewValidationError("vehicle service unavailable: " + err.Error())
	}
	fmt.Printf("[DEBUG] Vehicle service response status: %d\n", resp.StatusCode)
	defer resp.Body.Close()
	// Read and log the response body for debugging
	var rawBody []byte
	rawBody, err = io.ReadAll(resp.Body)
	if err != nil {
		return nil, models.NewValidationError("failed to read vehicle response body: " + err.Error())
	}
	fmt.Printf("[DEBUG] Vehicle service response body: %s\n", string(rawBody))
	if resp.StatusCode != http.StatusOK {
		return nil, models.NewValidationError("vehicle not found (status code: " + strconv.Itoa(resp.StatusCode) + ")")
	}
	// Decode from the rawBody instead of resp.Body (since it's already read)
	var vehicleResp struct {
		ID           int64  `json:"id"`
		CompanyID    int64  `json:"companyId"`
		CompanyName  string `json:"companyName"`
		Capacity     int    `json:"capacity"`
		LicensePlate string `json:"licensePlate"`
		ServiceType  string `json:"serviceType"`
		Driver       *struct {
			ID        int64  `json:"id"`
			FirstName string `json:"firstName"`
			LastName  string `json:"lastName"`
			Phone     string `json:"phone"`
		} `json:"driver"`
		Status string `json:"status"` // Add status field
	}
	if err := json.Unmarshal(rawBody, &vehicleResp); err != nil {
		return nil, models.NewValidationError("invalid vehicle response: " + err.Error())
	}

	// Check existing trips only when new trip requests auto-return.
	// In that mode, allow at most one active auto-return trip per vehicle.
	currentTrips, err := s.tripRepo.GetTripsByVehicleID(request.VehicleID)
	if err != nil {
		return nil, models.NewValidationError("could not check vehicle's current trips")
	}
	if request.AutoReturn {
		for _, t := range currentTrips {
			if t.AutoReturn && (t.Status == "SCHEDULED" || t.Status == "IN_PROGRESS") {
				return nil, models.NewValidationError("vehicle already has an active auto-return trip")
			}
		}
	}

	driverID := int64(0)
	driverName := ""
	driverPhone := ""
	if vehicleResp.Driver != nil {
		driverID = vehicleResp.Driver.ID
		driverName = fmt.Sprintf("%s %s", vehicleResp.Driver.FirstName, vehicleResp.Driver.LastName)
		driverPhone = vehicleResp.Driver.Phone
	}

	serviceType := vehicleResp.ServiceType
	if serviceType == "" {
		serviceType = "PASSENGER_CARGO"
	}

	vehicle := models.Vehicle{
		ID:           vehicleResp.ID,
		CompanyID:    vehicleResp.CompanyID,
		CompanyName:  vehicleResp.CompanyName,
		Capacity:     vehicleResp.Capacity,
		LicensePlate: vehicleResp.LicensePlate,
		ServiceType:  serviceType,
		Driver: models.DriverSnapshot{
			ID:    driverID,
			Name:  driverName,
			Phone: driverPhone,
		},
	}

	// Cargo-only vehicles cannot be used for passenger trips/bookings.
	if !vehicle.IsPassengerCapable() {
		return nil, models.NewValidationError("vehicle is cargo-only and cannot be used for passenger trips")
	}

	// Determine trip price: use provided price or route price
	var tripPrice *float64
	if request.Price != nil {
		tripPrice = request.Price
	} else {
		tripPrice = &route.RoutePrice
	}

	// Create the trip
	trip := &models.Trip{
		RouteID:            request.RouteID,
		VehicleID:          request.VehicleID,
		Vehicle:            vehicle,
		Status:             "SCHEDULED",
		DepartureTime:      request.DepartureTime,
		ConnectionMode:     request.ConnectionMode,
		Price:              tripPrice,
		Notes:              request.Notes,
		Seats:              vehicle.Capacity,
		RemainingSeats:     func(v int) *int { vv := v; return &vv }(vehicle.Capacity),
		IsReversed:         request.IsReversed,
		HasCustomWaypoints: !request.NoWaypoints && len(request.CustomWaypoints) > 0,
		AutoReturn:         request.AutoReturn,
	}

	// Validate trip
	if err := trip.Validate(); err != nil {
		return nil, models.NewValidationError(err.Error())
	}

	var createdTrip *models.Trip

	// Domain rows and the canonical outbox fact commit together. Legacy
	// fanout/SSE/search side effects stay outside the transaction.
	err = s.withLifecycleWrite(func(tx TripWriteTx) error {
		trips := tx.Trips()

		// Create trip in database
		if err := trips.Create(trip); err != nil {
			return err
		}

		// Create waypoints based on the request parameters
		if request.NoWaypoints {
			// Include only passthrough waypoints from the route
			waypoints := route.Waypoints
			if request.IsReversed {
				for i := len(waypoints) - 1; i >= 0; i-- {
					rw := waypoints[i]
					if !rw.IsPassThrough {
						continue
					}
					tw := &models.TripWaypoint{
						TripID:        trip.ID,
						LocationID:    rw.LocationID,
						Order:         len(waypoints) - i,
						Price:         nil,
						IsCustom:      false,
						IsPassThrough: true,
					}
					if err := trips.CreateWaypoint(tw); err != nil {
						return err
					}
				}
			} else {
				for _, rw := range waypoints {
					if !rw.IsPassThrough {
						continue
					}
					tw := &models.TripWaypoint{
						TripID:        trip.ID,
						LocationID:    rw.LocationID,
						Order:         rw.Order,
						Price:         nil,
						IsCustom:      false,
						IsPassThrough: true,
					}
					if err := trips.CreateWaypoint(tw); err != nil {
						return err
					}
				}
			}
		} else if len(request.CustomWaypoints) > 0 {
			// Use custom waypoints but ensure route passthroughs are included
			customByLocation := make(map[int64]models.CreateCustomWaypoint)
			for _, cw := range request.CustomWaypoints {
				customByLocation[cw.LocationID] = cw
			}
			var tripWaypoints []models.TripWaypoint
			for _, customWaypoint := range request.CustomWaypoints {
				if err := s.locationRepo.ValidateExists(customWaypoint.LocationID); err != nil {
					return models.NewValidationError("invalid location in custom waypoints " + strconv.FormatInt(customWaypoint.LocationID, 10))
				}
				isPass := false
				for _, rw := range route.Waypoints {
					if rw.IsPassThrough && rw.LocationID == customWaypoint.LocationID {
						isPass = true
						break
					}
				}
				tripWaypoints = append(tripWaypoints, models.TripWaypoint{
					TripID:            trip.ID,
					LocationID:        customWaypoint.LocationID,
					Order:             customWaypoint.Order,
					Price:             customWaypoint.Price,
					RemainingTime:     customWaypoint.RemainingTime,
					RemainingDistance: customWaypoint.RemainingDistance,
					IsCustom:          true,
					IsPassThrough:     isPass,
				})
			}
			for _, rw := range route.Waypoints {
				if !rw.IsPassThrough {
					continue
				}
				if _, ok := customByLocation[rw.LocationID]; ok {
					continue
				}
				tripWaypoints = append(tripWaypoints, models.TripWaypoint{
					TripID:        trip.ID,
					LocationID:    rw.LocationID,
					Order:         rw.Order,
					Price:         nil,
					IsCustom:      false,
					IsPassThrough: true,
				})
			}
			sort.SliceStable(tripWaypoints, func(i, j int) bool { return tripWaypoints[i].Order < tripWaypoints[j].Order })
			for i := range tripWaypoints {
				tripWaypoints[i].Order = i + 1
				wp := tripWaypoints[i]
				if err := trips.CreateWaypoint(&wp); err != nil {
					return err
				}
			}
		} else {
			// Use route waypoints
			waypoints := route.Waypoints
			if request.IsReversed {
				totalPrice := *tripPrice
				for i := len(waypoints) - 1; i >= 0; i-- {
					routeWaypoint := waypoints[i]
					var pricePtr *float64
					if routeWaypoint.IsPassThrough || routeWaypoint.Price == nil {
						pricePtr = nil
					} else {
						calculated := totalPrice - *routeWaypoint.Price
						if calculated <= 0 {
							min := 0.01
							pricePtr = &min
						} else {
							cp := calculated
							pricePtr = &cp
						}
					}
					tripWaypoint := &models.TripWaypoint{
						TripID:        trip.ID,
						LocationID:    routeWaypoint.LocationID,
						Order:         len(waypoints) - i,
						Price:         pricePtr,
						IsCustom:      false,
						IsPassThrough: routeWaypoint.IsPassThrough,
					}

					if err := trips.CreateWaypoint(tripWaypoint); err != nil {
						return err
					}
				}
			} else {
				for _, routeWaypoint := range waypoints {
					tripWaypoint := &models.TripWaypoint{
						TripID:        trip.ID,
						LocationID:    routeWaypoint.LocationID,
						Order:         routeWaypoint.Order,
						Price:         routeWaypoint.Price,
						IsCustom:      false,
						IsPassThrough: routeWaypoint.IsPassThrough,
					}

					if err := trips.CreateWaypoint(tripWaypoint); err != nil {
						return err
					}
				}
			}
		}

		// Return the complete trip with relationships but without route waypoints.
		createdTrip, err = trips.GetByIDWithRelations(trip.ID)
		if err != nil {
			return err
		}
		createdTrip.Route.Waypoints = nil
		adjustRouteForReversed(createdTrip)

		if logSvc := s.lifecycleLogService(tx); logSvc != nil {
			tripLogID, _ := logSvc.LogTripUpdate(createdTrip, "created")
			for _, wp := range createdTrip.Waypoints {
				_ = logSvc.LogWaypointUpdate(&wp, createdTrip.ID, "created", tripLogID)
			}
		}

		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "created", *createdTrip)
	})
	if err != nil {
		return nil, err
	}

	// Publish event to RabbitMQ fanout exchange
	if s.rabbitMQService != nil && s.tripExchange != "" {
		_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "created", *createdTrip)
	}

	// Broadcast SSE event
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: "created",
			Data:  *createdTrip,
		})
	}

	// Post trip update immediately for creation
	if s.poster != nil && s.scheduler != nil {
		companyID := createdTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			s.poster.PostTripUpdate(companyID, createdTrip)
		}
	}

	s.syncTrip(createdTrip)

	return createdTrip, nil
}

func (s *TripService) UpdateTripProgress(id int64, update *models.TripProgressUpdate) (*models.Trip, error) {
	// Get current trip
	trip, err := s.tripRepo.GetByIDWithRelations(id)
	if err != nil {
		return nil, errors.New("trip not found")
	}

	// Only allow updates for trips that have started
	if trip.Status == "SCHEDULED" && update.Status != nil && *update.Status != "IN_PROGRESS" {
		return nil, errors.New("trip must be started before updating progress")
	}

	shouldCreateAutoReturn := trip.AutoReturn && trip.Status != "COMPLETED" && update.Status != nil && *update.Status == "COMPLETED"

	// Update trip fields
	updates := make(map[string]interface{})
	if update.Status != nil {
		updates["status"] = *update.Status
		updates["updated_at"] = time.Now()
	}
	if update.RemainingTimeToDestination != nil {
		updates["remaining_time_to_destination"] = *update.RemainingTimeToDestination
	}
	if update.RemainingDistanceToDestination != nil {
		updates["remaining_distance_to_destination"] = *update.RemainingDistanceToDestination
	}
	if update.CurrentSpeed != nil {
		updates["current_speed"] = *update.CurrentSpeed
	}
	if update.CurrentLatitude != nil {
		updates["current_latitude"] = *update.CurrentLatitude
	}
	if update.CurrentLongitude != nil {
		updates["current_longitude"] = *update.CurrentLongitude
	}
	if update.CompletionTime != nil {
		updates["completion_time"] = *update.CompletionTime
	}

	// Determine event name (use 'cancelled' when status becomes CANCELLED)
	eventName := "updated"
	if update.Status != nil && *update.Status == "CANCELLED" {
		eventName = "cancelled"
	}

	var updatedTrip *models.Trip

	err = s.withLifecycleWrite(func(tx TripWriteTx) error {
		trips := tx.Trips()

		if len(updates) > 0 {
			if err := trips.UpdateProgress(id, updates); err != nil {
				return err
			}
		}

		// Update waypoint progress
		if len(update.WaypointUpdates) > 0 {
			for _, waypointUpdate := range update.WaypointUpdates {
				waypointUpdates := make(map[string]interface{})
				if waypointUpdate.RemainingTime != nil {
					waypointUpdates["remaining_time"] = *waypointUpdate.RemainingTime
				}
				if waypointUpdate.RemainingDistance != nil {
					waypointUpdates["remaining_distance"] = *waypointUpdate.RemainingDistance
				}
				waypointUpdates["updated_at"] = time.Now()

				if err := trips.UpdateWaypointProgress(waypointUpdate.WaypointID, waypointUpdates); err != nil {
					return err
				}
			}
		}

		// Mark waypoint as passed if provided
		if update.PassedWaypointID != nil {
			timestamp := time.Now().Unix()
			if err := trips.MarkWaypointPassed(*update.PassedWaypointID, timestamp); err != nil {
				return err
			}
		}

		// Automatically update waypoint progress for IN_PROGRESS trips
		if trip.Status == "IN_PROGRESS" {
			if err := updateWaypointProgressWithRepo(trips, id); err != nil {
				log.Printf("[UpdateTripProgress] Failed to update waypoint progress: %v", err)
				// Don't fail the entire update, just log the error
			}
		}

		updatedTrip, err = trips.GetByIDWithRelations(id)
		if err != nil {
			return err
		}
		updatedTrip.Route.Waypoints = nil
		adjustRouteForReversed(updatedTrip)

		if logSvc := s.lifecycleLogService(tx); logSvc != nil {
			tripLogID, _ := logSvc.LogTripUpdate(updatedTrip, "updated")
			if len(update.WaypointUpdates) > 0 {
				for _, wpUpdate := range update.WaypointUpdates {
					for _, wp := range updatedTrip.Waypoints {
						if wp.ID == wpUpdate.WaypointID {
							_ = logSvc.LogWaypointUpdate(&wp, updatedTrip.ID, "updated", tripLogID)
							break
						}
					}
				}
			}
			if update.PassedWaypointID != nil {
				for _, wp := range updatedTrip.Waypoints {
					if wp.ID == *update.PassedWaypointID {
						_ = logSvc.LogWaypointUpdate(&wp, updatedTrip.ID, "passed", tripLogID)
						break
					}
				}
			}
		}

		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), eventName, *updatedTrip)
	})
	if err != nil {
		return nil, err
	}

	// Publish event to RabbitMQ
	if s.rabbitMQService != nil {
		_ = s.rabbitMQService.PublishTripEvent(eventName, *updatedTrip)
	}

	// Broadcast SSE event
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: eventName,
			Data:  *updatedTrip,
		})
	}

	// Handle trip update posting
	if s.poster != nil && s.scheduler != nil {
		companyID := updatedTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			// Check if this is a status change that requires immediate posting
			isStatusChange := update.Status != nil &&
				(*update.Status == "IN_PROGRESS" || *update.Status == "CANCELLED" || *update.Status == "COMPLETED")

			if isStatusChange {
				// Post immediately for status changes
				s.poster.PostTripUpdate(companyID, updatedTrip)
			} else {
				// Queue for batch update (1 minute interval)
				s.queueTripForBatch(companyID, *updatedTrip)
			}
		}
	}

	if shouldCreateAutoReturn {
		if _, err := s.createAutoReturnTripFromCompleted(updatedTrip); err != nil {
			log.Printf("[AutoReturn] Failed to create return trip from progress update for trip %d: %v", updatedTrip.ID, err)
		}
	}

	// Trip status changed — sync vehicle occupancy. Only started (IN_PROGRESS)
	// trips occupy/release a vehicle; scheduled trips do not affect it.
	if statusVal, ok := updates["status"]; ok {
		if statusStr, ok2 := statusVal.(string); ok2 {
			s.syncOccupancyFromTransition(trip.Status, statusStr, updatedTrip.VehicleID, updatedTrip.ID)
		}
	}

	s.syncTrip(updatedTrip)

	return updatedTrip, nil
}

func (s *TripService) StartTrip(id int64) (*models.Trip, error) {
	trip, err := s.tripRepo.GetByID(id)
	if err != nil {
		return nil, errors.New("trip not found")
	}

	if trip.Status != "SCHEDULED" {
		return nil, errors.New("trip must be scheduled to start")
	}

	updates := map[string]interface{}{
		"status":     "IN_PROGRESS",
		"updated_at": time.Now(),
	}

	var startedTrip *models.Trip

	err = s.withLifecycleWrite(func(tx TripWriteTx) error {
		trips := tx.Trips()
		if err := trips.UpdateProgress(id, updates); err != nil {
			return err
		}

		// Automatically update waypoint progress when trip starts
		if err := updateWaypointProgressWithRepo(trips, id); err != nil {
			log.Printf("[StartTrip] Failed to update waypoint progress: %v", err)
			// Don't fail the entire operation, just log the error
		}

		startedTrip, err = trips.GetByIDWithRelations(id)
		if err != nil {
			return err
		}
		startedTrip.Route.Waypoints = nil
		adjustRouteForReversed(startedTrip)

		if logSvc := s.lifecycleLogService(tx); logSvc != nil {
			_, _ = logSvc.LogTripUpdate(startedTrip, "started")
		}

		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "started", *startedTrip)
	})
	if err != nil {
		return nil, err
	}

	// Publish event to RabbitMQ fanout exchange
	if s.rabbitMQService != nil && s.tripExchange != "" {
		_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "started", *startedTrip)
	} else if s.rabbitMQService != nil {
		_ = s.rabbitMQService.PublishTripEvent("started", *startedTrip)
	}

	// Broadcast SSE event for trip start
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: "started",
			Data:  *startedTrip,
		})
	}

	// Post trip update immediately for start
	if s.poster != nil && s.scheduler != nil {
		companyID := startedTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			s.poster.PostTripUpdate(companyID, startedTrip)
		}
	}

	s.syncTrip(startedTrip)
	// Trip started — occupy the vehicle until the trip is completed,
	// cancelled or deleted.
	s.setVehicleOccupied(startedTrip.VehicleID, true)

	return startedTrip, nil
}

func (s *TripService) CompleteTrip(id int64) (*models.Trip, error) {
	trip, err := s.tripRepo.GetByID(id)
	if err != nil {
		return nil, errors.New("trip not found")
	}

	if trip.Status != "IN_PROGRESS" {
		return nil, errors.New("trip must be in progress to complete")
	}

	completionTime := time.Now().Unix()
	updates := map[string]interface{}{
		"status":          "COMPLETED",
		"completion_time": completionTime,
		"updated_at":      time.Now(),
	}

	var completedTrip *models.Trip

	err = s.withLifecycleWrite(func(tx TripWriteTx) error {
		trips := tx.Trips()
		if err := trips.UpdateProgress(id, updates); err != nil {
			return err
		}

		completedTrip, err = trips.GetByIDWithRelations(id)
		if err != nil {
			return err
		}
		completedTrip.Route.Waypoints = nil
		adjustRouteForReversed(completedTrip)

		if logSvc := s.lifecycleLogService(tx); logSvc != nil {
			_, _ = logSvc.LogTripUpdate(completedTrip, "completed")
		}

		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "completed", *completedTrip)
	})
	if err != nil {
		return nil, err
	}

	// Publish event to RabbitMQ fanout exchange
	if s.rabbitMQService != nil && s.tripExchange != "" {
		_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "completed", *completedTrip)
	} else if s.rabbitMQService != nil {
		_ = s.rabbitMQService.PublishTripEvent("completed", *completedTrip)
	}

	// Broadcast SSE event for trip completion
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: "completed",
			Data:  *completedTrip,
		})
	}

	// Post trip update immediately for completion
	if s.poster != nil && s.scheduler != nil {
		companyID := completedTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			s.poster.PostTripUpdate(companyID, completedTrip)
		}
	}

	if completedTrip.AutoReturn {
		if _, err := s.createAutoReturnTripFromCompleted(completedTrip); err != nil {
			log.Printf("[AutoReturn] Failed to create return trip from completed trip %d: %v", completedTrip.ID, err)
		}
	}

	// Recompute vehicle occupancy after completion (only started trips occupy).
	s.syncVehicleOccupancy(completedTrip.VehicleID, completedTrip.ID)

	s.syncTrip(completedTrip)

	return completedTrip, nil
}

func (s *TripService) GetTripByID(id int64) (*models.Trip, error) {
	trip, err := s.tripRepo.GetByIDWithRelations(id)
	if err != nil {
		return nil, err
	}

	trip.Route.Waypoints = nil
	// If reversed, swap route origin/destination for response consistency
	adjustRouteForReversed(trip)

	return trip, nil
}

func (s *TripService) GetAllTrips() ([]models.Trip, error) {
	trips, err := s.tripRepo.GetAll()
	if err != nil {
		return nil, err
	}

	// Clear route waypoints and adjust origin/destination for all trips
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}

	return trips, nil
}

func (s *TripService) GetTripsByStatus(status string) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByStatus(status)
	if err != nil {
		return nil, err
	}

	// Clear route waypoints and adjust origin/destination for all trips
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}

	return trips, nil
}

func (s *TripService) GetTripsByCarPlate(carPlate string) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByCarPlate(carPlate)
	if err != nil {
		return nil, err
	}

	// Clear route waypoints and adjust origin/destination for all trips
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}

	return trips, nil
}

func (s *TripService) GetTripProgress(id int64) (*models.Trip, error) {
	trip, err := s.tripRepo.GetByIDWithRelations(id)
	if err != nil {
		return nil, errors.New("trip not found")
	}

	trip.Route.Waypoints = nil
	// If reversed, swap route origin/destination for response consistency
	adjustRouteForReversed(trip)

	return trip, nil
}

func (s *TripService) GetTripsByFilters(origin, destination, company string) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByFilters(origin, destination, company)
	if err != nil {
		return nil, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, nil
}

func (s *TripService) GetTripsByFiltersPaginated(origin, destination, company string, limit, offset int) ([]models.Trip, int64, error) {
	return s.GetTripsByFiltersPaginatedCtx(context.Background(), origin, destination, company, limit, offset)
}

func (s *TripService) GetTripsByFiltersPaginatedCtx(ctx context.Context, origin, destination, company string, limit, offset int) ([]models.Trip, int64, error) {
	if s.search != nil {
		page := 1
		if limit > 0 {
			page = offset/limit + 1
		}
		trips, total, err := s.search.SearchTripsPaginated(ctx, search.TripFilters{
			Origin:      origin,
			Destination: destination,
			Company:     company,
		}, page, limit)
		if err != nil {
			if ctx.Err() != nil {
				return nil, 0, ctx.Err()
			}
			log.Printf("[trip-search] search provider error (falling back to SQL): %v", err)
		} else {
			for i := range trips {
				trips[i].Route.Waypoints = nil
				adjustRouteForReversed(&trips[i])
			}
			return trips, total, nil
		}
	}
	trips, total, err := s.tripRepo.GetTripsByFiltersPaginated(origin, destination, company, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

func (s *TripService) GetTripsByVehicleID(vehicleID int64) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByVehicleID(vehicleID)
	if err != nil {
		return nil, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, nil
}

func (s *TripService) GetTripsByVehicleIDPaginated(vehicleID int64, statuses []string, limit, offset int) ([]models.Trip, int64, error) {
	trips, total, err := s.tripRepo.GetTripsByVehicleIDPaginated(vehicleID, statuses, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

func (s *TripService) UpdateLatestVehicleTripAutoReturn(vehicleID int64, autoReturn bool) (*models.Trip, error) {
	latestTrip, err := s.tripRepo.GetLatestTripByVehicleID(vehicleID)
	if err != nil {
		return nil, errors.New("latest trip not found for vehicle")
	}

	updates := map[string]interface{}{
		"auto_return": autoReturn,
		"updated_at":  time.Now(),
	}
	if err := s.tripRepo.UpdateProgress(latestTrip.ID, updates); err != nil {
		return nil, err
	}

	updatedTrip, err := s.tripRepo.GetByIDWithRelations(latestTrip.ID)
	if err != nil {
		return nil, err
	}

	updatedTrip.Route.Waypoints = nil
	adjustRouteForReversed(updatedTrip)

	return updatedTrip, nil
}

func (s *TripService) GetTripsByDriverID(driverID int64) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByDriverID(driverID)
	if err != nil {
		return nil, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, nil
}

func (s *TripService) GetTripsByDriverIDPaginated(driverID int64, statuses []string, limit, offset int) ([]models.Trip, int64, error) {
	trips, total, err := s.tripRepo.GetTripsByDriverIDPaginated(driverID, statuses, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

func (s *TripService) GetTripsByCompanyID(companyID int64, driverID *int64, vehicleID *int64, fromDate *time.Time, afterTripID *int64, limit, offset int) ([]models.Trip, int64, error) {
	trips, total, err := s.tripRepo.GetTripsByCompanyID(companyID, driverID, vehicleID, fromDate, afterTripID, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

// GetAllTripsInternal gets all trips from last 30 days with optional filters
func (s *TripService) GetAllTripsInternal(lastUpdateTime *time.Time, limit, offset int) ([]models.Trip, int64, error) {
	trips, total, err := s.tripRepo.GetAllTripsInternal(lastUpdateTime, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

func (s *TripService) GetDriverMetrics(driverID int64) (*models.DriverMetrics, error) {
	return s.tripRepo.GetDriverMetrics(driverID)
}

func (s *TripService) GetTripsByCityRoute(cityRoute bool) ([]models.Trip, error) {
	trips, err := s.tripRepo.GetTripsByCityRoute(cityRoute)
	if err != nil {
		return nil, err
	}
	// Clear route waypoints and adjust origin/destination for all trips
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, nil
}

// UpdateTripFromNavigaEvent consumes a NavigaTripUpdateEvent and maps it to our DB schema
func (s *TripService) UpdateTripFromNavigaEvent(evt models.NavigaTripUpdateEvent) (*models.Trip, error) {
	tripID := evt.Trip.ID
	// Ensure trip exists and load waypoints
	trip, err := s.tripRepo.GetByIDWithRelations(tripID)
	if err != nil {
		return nil, fmt.Errorf("trip not found: %w", err)
	}

	log.Printf("[NavigaUpdate] Inbound trip=%d status=%s source=%s ts=%d waypoints=%d", tripID, evt.Trip.Status, evt.Source, evt.Timestamp.Unix(), len(evt.Trip.WaypointProgresses))

	// Plausibility guard: a waypoint whose state is DONE/ARRIVED but still reports a
	// large remaining distance (well beyond Navigation's arrival radius ~20m) is a bad
	// event (e.g. bogus far-away GPS snap) — do not mark it as passed.
	const passedRemainingMaxMeters = 200.0

	// Do not update trip if already cancelled in database
	if trip.Status == "CANCELLED" {
		log.Printf("[NavigaUpdate] Trip %d is CANCELLED, skipping status update from Naviga", tripID)
		return trip, nil
	}

	// Map Naviga status to local status
	statusMap := map[string]string{
		"CREATED":   "SCHEDULED",
		"ACTIVE":    "IN_PROGRESS",
		"COMPLETED": "COMPLETED",
		"DELETED":   "CANCELLED",
	}
	mappedStatus, has := statusMap[evt.Trip.Status]
	if !has {
		mappedStatus = trip.Status // keep existing if unknown
	}

	updates := map[string]interface{}{
		"updated_at": time.Now(),
	}
	shouldCreateAutoReturn := false
	if mappedStatus != "" && mappedStatus != trip.Status {
		updates["status"] = mappedStatus
		if mappedStatus == "COMPLETED" && trip.AutoReturn {
			shouldCreateAutoReturn = true
		}
	}

	// Canonical navigation completion carries no waypoint progress, so record
	// its completion time here. The waypoint-specific path below can refine it
	// when an ARRIVED timestamp is present.
	if mappedStatus == "COMPLETED" {
		if evt.Trip.CompletedAt != nil && !evt.Trip.CompletedAt.IsZero() {
			updates["completion_time"] = evt.Trip.CompletedAt.Unix()
		} else if !evt.Timestamp.IsZero() {
			updates["completion_time"] = evt.Timestamp.Unix()
		}
	}

	// Current location updates (convert m/s to km/h for speed)
	if evt.Trip.CurrentLocation != nil {
		spdKmh := evt.Trip.CurrentLocation.Speed * 3.6
		updates["current_speed"] = spdKmh
		updates["current_latitude"] = evt.Trip.CurrentLocation.Latitude
		updates["current_longitude"] = evt.Trip.CurrentLocation.Longitude
	}

	// Waypoint progress mapping. Navigation publishes a 1-based waypointIndex
	// into the original waypoint array (index 0 is the origin when
	// includeOrigin=true); our DB waypoint `order` is also 1-based for
	// non-origin stops. Older publishers omitted the index entirely.
	if len(evt.Trip.WaypointProgresses) > 0 {
		// Build order->waypoint map from existing trip
		byOrder := make(map[int]*models.TripWaypoint, len(trip.Waypoints))
		for i := range trip.Waypoints {
			wp := &trip.Waypoints[i]
			byOrder[wp.Order] = wp
		}

		// Use the event's index directly when present. Fall back to the 1-based
		// batch position only for legacy events with no usable index. When some
		// progresses carry an index, a zero index is the origin and is skipped.
		hasIndexedProgress := false
		for _, prog := range evt.Trip.WaypointProgresses {
			if prog.WaypointIndex > 0 {
				hasIndexedProgress = true
				break
			}
		}
		orders := make([]int, len(evt.Trip.WaypointProgresses))
		destIdx := -1
		for idx, prog := range evt.Trip.WaypointProgresses {
			if prog.WaypointIndex > 0 {
				orders[idx] = prog.WaypointIndex
				destIdx = idx
				continue
			}
			if hasIndexedProgress {
				log.Printf("[NavigaUpdate] Skipping origin waypoint progress trip=%d position=%d waypointIndex=%d; origin is not a trip waypoint", tripID, idx, prog.WaypointIndex)
				continue
			}
			// Legacy event without waypointIndex: positional 1-based fallback.
			orders[idx] = idx + 1
			destIdx = idx
		}

		if destIdx < 0 {
			log.Printf("[NavigaUpdate] Trip=%d has only origin waypoint progresses; skipping waypoint mapping", tripID)
		} else {
			// The last non-origin progress is the destination. Destination
			// remaining distance/time are written from it even if already passed.
			destProg := evt.Trip.WaypointProgresses[destIdx]
			rd := destProg.RemainingDistance
			rt := destProg.RemainingTime
			rdPtr := rd
			rtInt := int64(rt)
			updates["remaining_distance_to_destination"] = rdPtr
			updates["remaining_time_to_destination"] = rtInt

			log.Printf("[NavigaUpdate] Parsed trip=%d mapped_status=%s dest_state=%s remaining_distance=%.2f remaining_time=%.0f", tripID, mappedStatus, destProg.State, destProg.RemainingDistance, destProg.RemainingTime)

			// Find the first non-passed waypoint to mark as is_next
			var nextWaypointOrder int = -1
			for idx, prog := range evt.Trip.WaypointProgresses {
				if idx == destIdx || orders[idx] == 0 {
					continue // skip destination and origin progress
				}
				if prog.State != "DONE" && prog.State != "ARRIVED" {
					nextWaypointOrder = orders[idx]
					break
				}
			}

			// Apply waypoint updates to intermediates. DB order is the 1-based
			// waypointIndex reported by Navigation (idx+1 only for legacy events).
			for idx, prog := range evt.Trip.WaypointProgresses {
				if idx == destIdx || orders[idx] == 0 {
					continue // destination handled separately
				}
				order := orders[idx]
				if wp, ok := byOrder[order]; ok {
					// Skip updating waypoints that are already marked as passed
					if wp.IsPassed {
						continue
					}

					wupd := map[string]interface{}{
						"updated_at":         time.Now(),
						"remaining_distance": prog.RemainingDistance,
						"remaining_time":     int64(prog.RemainingTime),
					}
					// Passed logic: mark DONE or ARRIVED as passed
					if (prog.State == "DONE" || prog.State == "ARRIVED") && prog.RemainingDistance <= passedRemainingMaxMeters {
						wupd["is_passed"] = true
						wupd["is_next"] = false // ensure not marked as next if passed
						// Use arrivedAt if valid, otherwise use event timestamp
						if prog.ArrivedAt != nil && !prog.ArrivedAt.IsZero() {
							wupd["passed_timestamp"] = prog.ArrivedAt.Unix()
						} else {
							wupd["passed_timestamp"] = evt.Timestamp.Unix()
						}
					} else if prog.State == "APPROACHING" {
						// APPROACHING waypoints are not passed
						wupd["is_passed"] = false
						// Mark as next only if this is the first non-passed waypoint
						wupd["is_next"] = (order == nextWaypointOrder)
					}
					if err := s.tripRepo.UpdateWaypointProgress(wp.ID, wupd); err != nil {
						log.Printf("[NavigaUpdate] Failed to update waypoint %d (order=%d): %v", wp.ID, order, err)
					}
				}
			}

			// Handle destination waypoint (last non-origin progress)
			destOrder := orders[destIdx]
			if destWp, ok := byOrder[destOrder]; ok {
				// Only update destination if not already passed
				if !destWp.IsPassed {
					destUpd := map[string]interface{}{
						"updated_at":         time.Now(),
						"remaining_distance": destProg.RemainingDistance,
						"remaining_time":     int64(destProg.RemainingTime),
					}
					// ARRIVED state marks the destination as reached (guard against bogus
					// far-away GPS events: only when the reported remaining distance is sane)
					if destProg.State == "ARRIVED" && destProg.RemainingDistance <= passedRemainingMaxMeters {
						destUpd["is_passed"] = true
						destUpd["is_next"] = false
						// Use arrivedAt if valid, otherwise use event timestamp
						if destProg.ArrivedAt != nil && !destProg.ArrivedAt.IsZero() {
							destUpd["passed_timestamp"] = destProg.ArrivedAt.Unix()
						} else {
							destUpd["passed_timestamp"] = evt.Timestamp.Unix()
						}
					} else if destProg.State == "APPROACHING" {
						// Destination is approaching (next stop after all intermediates)
						destUpd["is_passed"] = false
						destUpd["is_next"] = (destOrder == nextWaypointOrder)
					}
					if err := s.tripRepo.UpdateWaypointProgress(destWp.ID, destUpd); err != nil {
						log.Printf("[NavigaUpdate] Failed to update destination waypoint %d: %v", destWp.ID, err)
					}
				}
			}

			// If destination reached, complete trip and mark all intermediates as passed
			if destProg.State == "ARRIVED" || evt.Trip.Status == "COMPLETED" {
				updates["status"] = "COMPLETED"
				// Use arrivedAt if valid, otherwise try completedAt, otherwise use event timestamp
				if destProg.ArrivedAt != nil && !destProg.ArrivedAt.IsZero() {
					updates["completion_time"] = destProg.ArrivedAt.Unix()
				} else if evt.Trip.CompletedAt != nil && !evt.Trip.CompletedAt.IsZero() {
					updates["completion_time"] = evt.Trip.CompletedAt.Unix()
				} else {
					updates["completion_time"] = evt.Timestamp.Unix()
				}
				// Mark all remaining non-passed waypoints as passed when trip completes
				for _, wp := range byOrder {
					if !wp.IsPassed {
						wupd := map[string]interface{}{
							"is_passed":  true,
							"is_next":    false,
							"updated_at": time.Now(),
						}
						// Use arrivedAt if valid, otherwise use event timestamp
						if destProg.ArrivedAt != nil && !destProg.ArrivedAt.IsZero() {
							wupd["passed_timestamp"] = destProg.ArrivedAt.Unix()
						} else {
							wupd["passed_timestamp"] = evt.Timestamp.Unix()
						}
						_ = s.tripRepo.UpdateWaypointProgress(wp.ID, wupd)
					}
				}
			}
		} // end of valid (non-origin-only) progresses
	}

	if err := s.tripRepo.UpdateProgress(tripID, updates); err != nil {
		return nil, err
	}

	// Refresh and broadcast
	updatedTrip, err := s.tripRepo.GetByIDWithRelations(tripID)
	if err != nil {
		return nil, err
	}
	updatedTrip.Route.Waypoints = nil
	adjustRouteForReversed(updatedTrip)

	// Log and SSE broadcast (do not republish to Rabbit for inbound updates)
	eventName := "updated"
	if status, ok := updates["status"]; ok {
		if statusStr, ok2 := status.(string); ok2 && statusStr == "CANCELLED" {
			eventName = "cancelled"
		}
	}

	if s.tripLogService != nil {
		_, _ = s.tripLogService.LogTripUpdate(updatedTrip, eventName)
	}
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{Event: eventName, Data: *updatedTrip})
	}

	// Optional posting
	if s.poster != nil && s.scheduler != nil {
		companyID := updatedTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			if updatedTrip.Status == "COMPLETED" || updatedTrip.Status == "CANCELLED" || updatedTrip.Status == "IN_PROGRESS" {
				s.poster.PostTripUpdate(companyID, updatedTrip)
			} else {
				s.queueTripForBatch(companyID, *updatedTrip)
			}
		}
	}

	if shouldCreateAutoReturn {
		if _, err := s.createAutoReturnTripFromCompleted(updatedTrip); err != nil {
			log.Printf("[AutoReturn] Failed to create return trip from Naviga completion for trip %d: %v", updatedTrip.ID, err)
		}
	}

	// Sync vehicle occupancy on Naviga status transitions (only started trips
	// occupy/release the vehicle).
	if statusVal, ok := updates["status"]; ok {
		if statusStr, ok2 := statusVal.(string); ok2 {
			s.syncOccupancyFromTransition(trip.Status, statusStr, updatedTrip.VehicleID, updatedTrip.ID)
		}
	}

	s.syncTrip(updatedTrip)

	return updatedTrip, nil
}

// UpdateTripFields updates arbitrary fields for a trip by id
func (s *TripService) UpdateTripFields(id int64, updates map[string]interface{}) error {
	return s.tripRepo.UpdateProgress(id, updates)
}

// GetTripsByFiltersWithCityRoute fetches trips filtered by origin, destination, company, and cityRoute (if provided)
func (s *TripService) GetTripsByFiltersWithCityRoute(origin, destination, company string, cityRoute *bool, limit, offset int) ([]models.Trip, int64, error) {
	return s.GetTripsByFiltersWithCityRouteCtx(context.Background(), origin, destination, company, cityRoute, limit, offset)
}

func (s *TripService) GetTripsByFiltersWithCityRouteCtx(ctx context.Context, origin, destination, company string, cityRoute *bool, limit, offset int) ([]models.Trip, int64, error) {
	if cityRoute == nil {
		return s.GetTripsByFiltersPaginatedCtx(ctx, origin, destination, company, limit, offset)
	}
	if s.search != nil {
		page := 1
		if limit > 0 {
			page = offset/limit + 1
		}
		trips, total, err := s.search.SearchTripsPaginated(ctx, search.TripFilters{
			Origin:      origin,
			Destination: destination,
			Company:     company,
			CityRoute:   cityRoute,
		}, page, limit)
		if err != nil {
			if ctx.Err() != nil {
				return nil, 0, ctx.Err()
			}
			log.Printf("[trip-search] search provider error (falling back to SQL): %v", err)
		} else {
			for i := range trips {
				trips[i].Route.Waypoints = nil
				adjustRouteForReversed(&trips[i])
			}
			return trips, total, nil
		}
	}
	trips, total, err := s.tripRepo.GetTripsByFiltersWithCityRoute(origin, destination, company, *cityRoute, limit, offset)
	if err != nil {
		return nil, 0, err
	}
	for i := range trips {
		trips[i].Route.Waypoints = nil
		adjustRouteForReversed(&trips[i])
	}
	return trips, total, nil
}

func (s *TripService) DeleteTrip(id int64) error {
	// Get the trip to check if it exists and get its status
	trip, err := s.tripRepo.GetByID(id)
	if err != nil {
		return errors.New("trip not found")
	}

	// Handle different trip statuses
	if trip.Status == "SCHEDULED" || trip.Status == "IN_PROGRESS" {
		// Cancel the trip instead of deleting it (first delete call)
		updates := map[string]interface{}{
			"status":     "CANCELLED",
			"updated_at": time.Now(),
		}

		var updatedTrip *models.Trip
		err = s.withLifecycleWrite(func(tx TripWriteTx) error {
			trips := tx.Trips()
			if err := trips.UpdateProgress(id, updates); err != nil {
				return err
			}

			updatedTrip, err = trips.GetByIDWithRelations(id)
			if err != nil {
				return err
			}
			updatedTrip.Route.Waypoints = nil
			adjustRouteForReversed(updatedTrip)

			if logSvc := s.lifecycleLogService(tx); logSvc != nil {
				_, _ = logSvc.LogTripUpdate(updatedTrip, "cancelled")
			}

			return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "cancelled", *updatedTrip)
		})
		if err != nil {
			return err
		}

		// Publish event to RabbitMQ fanout exchange
		if s.rabbitMQService != nil && s.tripExchange != "" {
			_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "cancelled", *updatedTrip)
		}

		// Broadcast SSE event for trip cancellation
		if s.sseService != nil {
			s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
				Event: "cancelled",
				Data:  *updatedTrip,
			})
		}

		// Post trip update immediately for cancellation
		if s.poster != nil && s.scheduler != nil {
			companyID := updatedTrip.Vehicle.CompanyID
			if s.scheduler.IsTimerActive(companyID) {
				s.poster.PostTripUpdate(companyID, updatedTrip)
			}
		}

		// Vehicle is released only if the cancelled/deleted trip was actually
		// ongoing (IN_PROGRESS). Cancelling a scheduled trip has no effect.
		if trip.Status == "IN_PROGRESS" {
			s.syncVehicleOccupancy(updatedTrip.VehicleID, updatedTrip.ID)
		}

		s.syncTrip(updatedTrip)

		return nil
	} else if trip.Status == "CANCELLED" {
		// Use the relation-loaded trip so both the fanout payload and the
		// canonical fact retain vehicle/route data before the row is deleted.
		var deletedPayload models.Trip = *trip
		err = s.withLifecycleWrite(func(tx TripWriteTx) error {
			trips := tx.Trips()
			tripForLog, getErr := trips.GetByIDWithRelations(id)
			if getErr == nil {
				deletedPayload = *tripForLog
				if logSvc := s.lifecycleLogService(tx); logSvc != nil {
					_, _ = logSvc.LogTripUpdate(tripForLog, "deleted")
				}
			}

			// Allow deletion of CANCELLED trips (second delete call)
			if err := trips.Delete(id); err != nil {
				return err
			}

			return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "deleted", deletedPayload)
		})
		if err != nil {
			return err
		}

		// Legacy fanout remains best-effort during migration.
		if s.rabbitMQService != nil && s.tripExchange != "" {
			_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "deleted", deletedPayload)
		}

		// Broadcast SSE event for trip deletion
		if s.sseService != nil {
			s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
				Event: "deleted",
				Data:  *trip,
			})
		}

		if s.search != nil {
			s.search.RemoveTrip(id)
		}

		return nil
	} else {
		// Cannot delete COMPLETED or NOT_COMPLETED trips
		return errors.New("cannot delete completed or not-completed trips")
	}
}

// syncTrip pushes a changed trip into the search index (best-effort, async).
func (s *TripService) syncTrip(trip *models.Trip) {
	if s.search == nil || trip == nil {
		return
	}
	s.search.SyncTrip(*trip)
}

// UpdateTripFromMQTT updates a trip with data from MQTT service without publishing back to RabbitMQ
func (s *TripService) UpdateTripFromMQTT(mqttTrip models.Trip) (*models.Trip, error) {
	// Get the existing trip to ensure it exists
	existingTrip, err := s.tripRepo.GetByIDWithRelations(mqttTrip.ID)
	if err != nil {
		return nil, fmt.Errorf("trip not found: %w", err)
	}

	shouldCreateAutoReturn := existingTrip.AutoReturn && existingTrip.Status != "COMPLETED" && mqttTrip.Status == "COMPLETED"

	// Prepare updates map with only the fields that should be updated from MQTT
	updates := make(map[string]interface{})

	// Update status if provided
	if mqttTrip.Status != "" {
		updates["status"] = mqttTrip.Status
	}

	// Update completion time if provided
	if mqttTrip.CompletionTime != nil {
		updates["completion_time"] = *mqttTrip.CompletionTime
	}

	// Update connection mode if provided
	if mqttTrip.ConnectionMode != "" {
		updates["connection_mode"] = mqttTrip.ConnectionMode
	}

	// Update notes if provided
	if mqttTrip.Notes != nil {
		updates["notes"] = *mqttTrip.Notes
	}

	// Update remaining time to destination if provided
	if mqttTrip.RemainingTimeToDestination != nil {
		updates["remaining_time_to_destination"] = *mqttTrip.RemainingTimeToDestination
	}

	// Update remaining distance to destination if provided
	if mqttTrip.RemainingDistanceToDestination != nil {
		updates["remaining_distance_to_destination"] = *mqttTrip.RemainingDistanceToDestination
	}

	// Update is reversed if provided
	updates["is_reversed"] = mqttTrip.IsReversed

	// Update current speed if provided
	if mqttTrip.CurrentSpeed != nil {
		updates["current_speed"] = *mqttTrip.CurrentSpeed
	}

	// Update current location if provided
	if mqttTrip.CurrentLatitude != nil {
		updates["current_latitude"] = *mqttTrip.CurrentLatitude
	}
	if mqttTrip.CurrentLongitude != nil {
		updates["current_longitude"] = *mqttTrip.CurrentLongitude
	}

	// Update has custom waypoints if provided
	updates["has_custom_waypoints"] = mqttTrip.HasCustomWaypoints

	// Always update the updated_at timestamp
	updates["updated_at"] = time.Now()

	// Update the trip in the database
	if err := s.tripRepo.UpdateProgress(mqttTrip.ID, updates); err != nil {
		return nil, fmt.Errorf("failed to update trip: %w", err)
	}

	// Update waypoints if provided in MQTT data
	if len(mqttTrip.Waypoints) > 0 {
		log.Printf("[UpdateTripFromMQTT] Processing %d waypoint updates for trip %d", len(mqttTrip.Waypoints), mqttTrip.ID)
		for _, waypointUpdate := range mqttTrip.Waypoints {
			waypointUpdates := make(map[string]interface{})

			// Update remaining time if provided
			if waypointUpdate.RemainingTime != nil {
				waypointUpdates["remaining_time"] = *waypointUpdate.RemainingTime
				log.Printf("[UpdateTripFromMQTT] Updating waypoint %d remaining_time: %d", waypointUpdate.ID, *waypointUpdate.RemainingTime)
			}

			// Update remaining distance if provided
			if waypointUpdate.RemainingDistance != nil {
				waypointUpdates["remaining_distance"] = *waypointUpdate.RemainingDistance
				log.Printf("[UpdateTripFromMQTT] Updating waypoint %d remaining_distance: %f", waypointUpdate.ID, *waypointUpdate.RemainingDistance)
			}

			// Update is_next flag
			waypointUpdates["is_next"] = waypointUpdate.IsNext
			log.Printf("[UpdateTripFromMQTT] Updating waypoint %d is_next: %t", waypointUpdate.ID, waypointUpdate.IsNext)

			// Update is_passed flag if provided
			waypointUpdates["is_passed"] = waypointUpdate.IsPassed
			log.Printf("[UpdateTripFromMQTT] Updating waypoint %d is_passed: %t", waypointUpdate.ID, waypointUpdate.IsPassed)

			// Update passed_timestamp if waypoint was marked as passed
			if waypointUpdate.IsPassed && waypointUpdate.PassedTimestamp != nil {
				waypointUpdates["passed_timestamp"] = *waypointUpdate.PassedTimestamp
				log.Printf("[UpdateTripFromMQTT] Updating waypoint %d passed_timestamp: %d", waypointUpdate.ID, *waypointUpdate.PassedTimestamp)
			}

			// Always update the updated_at timestamp for waypoints
			waypointUpdates["updated_at"] = time.Now()

			if err := s.tripRepo.UpdateWaypointProgress(waypointUpdate.ID, waypointUpdates); err != nil {
				log.Printf("[UpdateTripFromMQTT] Failed to update waypoint %d: %v", waypointUpdate.ID, err)
				return nil, fmt.Errorf("failed to update waypoint %d: %w", waypointUpdate.ID, err)
			}
			log.Printf("[UpdateTripFromMQTT] Successfully updated waypoint %d", waypointUpdate.ID)
		}
	} else {
		log.Printf("[UpdateTripFromMQTT] No waypoint updates provided for trip %d", mqttTrip.ID)
	}

	// Automatically update waypoint progress for IN_PROGRESS trips
	if mqttTrip.Status == "IN_PROGRESS" {
		if err := s.updateWaypointProgress(mqttTrip.ID); err != nil {
			log.Printf("[UpdateTripFromMQTT] Failed to update waypoint progress: %v", err)
			// Don't fail the entire update, just log the error
		}
	}

	// Get the updated trip with relations
	updatedTrip, err := s.tripRepo.GetByIDWithRelations(mqttTrip.ID)
	if err != nil {
		return nil, fmt.Errorf("failed to get updated trip: %w", err)
	}

	// Log trip update from MQTT
	if s.tripLogService != nil {
		tripLogID, _ := s.tripLogService.LogTripUpdate(updatedTrip, "updated")
		// Log waypoint updates if any were provided
		if len(mqttTrip.Waypoints) > 0 {
			for _, wpUpdate := range mqttTrip.Waypoints {
				// Find the waypoint in the updated trip
				for _, wp := range updatedTrip.Waypoints {
					if wp.ID == wpUpdate.ID {
						updateType := "updated"
						if wpUpdate.IsPassed {
							updateType = "passed"
						}
						_ = s.tripLogService.LogWaypointUpdate(&wp, updatedTrip.ID, updateType, tripLogID)
						break
					}
				}
			}
		}
	}

	// Broadcast SSE event for real-time updates (but don't publish to RabbitMQ)
	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: "updated",
			Data:  *updatedTrip,
		})
	}

	// Handle trip update posting for MQTT updates
	if s.poster != nil && s.scheduler != nil {
		companyID := updatedTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			// Check if this is a status change that requires immediate posting
			isStatusChange := mqttTrip.Status != "" &&
				(mqttTrip.Status == "IN_PROGRESS" || mqttTrip.Status == "CANCELLED" || mqttTrip.Status == "COMPLETED")

			if isStatusChange {
				// Post immediately for status changes
				s.poster.PostTripUpdate(companyID, updatedTrip)
			} else {
				// Queue for batch update (1 minute interval)
				s.queueTripForBatch(companyID, *updatedTrip)
			}
		}
	}

	if shouldCreateAutoReturn {
		if _, err := s.createAutoReturnTripFromCompleted(updatedTrip); err != nil {
			log.Printf("[AutoReturn] Failed to create return trip from MQTT completion for trip %d: %v", updatedTrip.ID, err)
		}
	}

	// Sync vehicle occupancy on MQTT status transitions (only started trips
	// occupy/release the vehicle).
	if statusVal, ok := updates["status"]; ok {
		if statusStr, ok2 := statusVal.(string); ok2 {
			s.syncOccupancyFromTransition(existingTrip.Status, statusStr, updatedTrip.VehicleID, updatedTrip.ID)
		}
	}

	s.syncTrip(updatedTrip)

	return updatedTrip, nil
}

func (s *TripService) createAutoReturnTripFromCompleted(completedTrip *models.Trip) (*models.Trip, error) {
	if completedTrip == nil {
		return nil, errors.New("completed trip is required")
	}
	if completedTrip.Price == nil || *completedTrip.Price <= 0 {
		return nil, errors.New("completed trip has invalid price for auto-return")
	}

	departureTime := time.Now().Unix()
	if completedTrip.CompletionTime != nil && *completedTrip.CompletionTime > 0 {
		departureTime = *completedTrip.CompletionTime
	}

	seats := completedTrip.Seats
	autoReturnTrip := &models.Trip{
		RouteID:            completedTrip.RouteID,
		VehicleID:          completedTrip.VehicleID,
		Vehicle:            completedTrip.Vehicle,
		Status:             "SCHEDULED",
		DepartureTime:      departureTime,
		ConnectionMode:     completedTrip.ConnectionMode,
		Price:              completedTrip.Price,
		Notes:              completedTrip.Notes,
		Seats:              seats,
		RemainingSeats:     &seats,
		IsReversed:         !completedTrip.IsReversed,
		HasCustomWaypoints: completedTrip.HasCustomWaypoints,
		AutoReturn:         true,
	}

	if err := autoReturnTrip.Validate(); err != nil {
		return nil, err
	}

	waypoints := append([]models.TripWaypoint(nil), completedTrip.Waypoints...)
	sort.Slice(waypoints, func(i, j int) bool {
		return waypoints[i].Order < waypoints[j].Order
	})

	var createdTrip *models.Trip
	var err error
	err = s.withLifecycleWrite(func(tx TripWriteTx) error {
		trips := tx.Trips()
		if err := trips.Create(autoReturnTrip); err != nil {
			return err
		}

		totalPrice := *completedTrip.Price
		for i := len(waypoints) - 1; i >= 0; i-- {
			source := waypoints[i]
			var pricePtr *float64
			if source.IsPassThrough || source.Price == nil {
				pricePtr = nil
			} else {
				reversedPrice := totalPrice - *source.Price
				if reversedPrice <= 0 {
					min := 0.01
					pricePtr = &min
				} else {
					priceCopy := reversedPrice
					pricePtr = &priceCopy
				}
			}

			newWaypoint := &models.TripWaypoint{
				TripID:        autoReturnTrip.ID,
				LocationID:    source.LocationID,
				Order:         len(waypoints) - i,
				Price:         pricePtr,
				IsPassThrough: source.IsPassThrough,
				IsCustom:      source.IsCustom,
			}

			if err := trips.CreateWaypoint(newWaypoint); err != nil {
				return err
			}
		}

		createdTrip, err = trips.GetByIDWithRelations(autoReturnTrip.ID)
		if err != nil {
			return err
		}
		createdTrip.Route.Waypoints = nil
		adjustRouteForReversed(createdTrip)

		if logSvc := s.lifecycleLogService(tx); logSvc != nil {
			tripLogID, _ := logSvc.LogTripUpdate(createdTrip, "created")
			for _, wp := range createdTrip.Waypoints {
				_ = logSvc.LogWaypointUpdate(&wp, createdTrip.ID, "created", tripLogID)
			}
		}

		return (canonicalTripEventEnqueuer{}).Enqueue(tx.Outbox(), "created", *createdTrip)
	})
	if err != nil {
		return nil, err
	}

	if s.rabbitMQService != nil && s.tripExchange != "" {
		_ = s.rabbitMQService.PublishTripEventToExchange(s.tripExchange, "created", *createdTrip)
	}

	if s.sseService != nil {
		s.sseService.BroadcastTripEventToSessions(models.TripEventMessage{
			Event: "created",
			Data:  *createdTrip,
		})
	}

	if s.poster != nil && s.scheduler != nil {
		companyID := createdTrip.Vehicle.CompanyID
		if s.scheduler.IsTimerActive(companyID) {
			s.poster.PostTripUpdate(companyID, createdTrip)
		}
	}

	return createdTrip, nil
}

// updateWaypointProgress automatically manages waypoint progress based on order
// Marks the first non-passed waypoint as is_next and clears is_next for others
func (s *TripService) updateWaypointProgress(tripID int64) error {
	return updateWaypointProgressWithRepo(s.tripRepo, tripID)
}

func updateWaypointProgressWithRepo(repo repository.TripRepository, tripID int64) error {
	// Get trip with waypoints
	trip, err := repo.GetByIDWithRelations(tripID)
	if err != nil {
		return fmt.Errorf("failed to get trip with waypoints: %w", err)
	}

	if len(trip.Waypoints) == 0 {
		return nil // No waypoints to update
	}

	// Sort waypoints by order
	waypoints := trip.Waypoints
	sort.Slice(waypoints, func(i, j int) bool {
		return waypoints[i].Order < waypoints[j].Order
	})

	// Find the first non-passed waypoint
	nextWaypointID := int64(0)
	for _, wp := range waypoints {
		if !wp.IsPassed {
			nextWaypointID = wp.ID
			break
		}
	}

	// Update all waypoints: clear is_next for all, then set is_next for the next one
	for _, wp := range waypoints {
		updates := map[string]interface{}{
			"is_next":    wp.ID == nextWaypointID,
			"updated_at": time.Now(),
		}

		if err := repo.UpdateWaypointProgress(wp.ID, updates); err != nil {
			log.Printf("[updateWaypointProgress] Failed to update waypoint %d: %v", wp.ID, err)
			return fmt.Errorf("failed to update waypoint %d: %w", wp.ID, err)
		}
	}

	log.Printf("[updateWaypointProgress] Updated waypoint progress for trip %d, next waypoint: %d", tripID, nextWaypointID)
	return nil
}

// GetTripLogs retrieves all logs for a specific trip
func (s *TripService) GetTripLogs(tripID int64) ([]models.TripLog, error) {
	if s.tripLogService == nil {
		return nil, nil
	}
	return s.tripLogService.GetTripLogs(tripID)
}

// queueTripForBatch adds a trip to the batch queue for a company
func (s *TripService) queueTripForBatch(companyID int64, trip models.Trip) {
	s.batchQueueMu.Lock()
	defer s.batchQueueMu.Unlock()

	// Use trip ID as key to avoid duplicates - keep only the latest version
	// Find and replace if exists, otherwise append
	found := false
	for i, queuedTrip := range s.batchQueues[companyID] {
		if queuedTrip.ID == trip.ID {
			s.batchQueues[companyID][i] = trip
			found = true
			break
		}
	}
	if !found {
		s.batchQueues[companyID] = append(s.batchQueues[companyID], trip)
	}
}

// processBatchQueues processes batch queues every 1 minute
func (s *TripService) processBatchQueues() {
	ticker := time.NewTicker(1 * time.Minute)
	defer ticker.Stop()

	for range ticker.C {
		s.batchQueueMu.Lock()
		queues := make(map[int64][]models.Trip)
		for companyID, trips := range s.batchQueues {
			if len(trips) > 0 {
				queues[companyID] = trips
				// Clear the queue after copying
				s.batchQueues[companyID] = []models.Trip{}
			}
		}
		s.batchQueueMu.Unlock()

		// Process each company's queue
		for companyID, trips := range queues {
			if s.scheduler != nil && s.scheduler.IsTimerActive(companyID) && s.poster != nil {
				// Post batch updates
				s.poster.PostBatchUpdates(companyID, trips)
			}
		}
	}
}

// adjustRouteForReversed swaps the route origin and destination (and their IDs)
// in the provided trip if the trip is marked as reversed. This affects only
// the in-memory representation returned to clients and does not persist changes
// to the underlying route.
func adjustRouteForReversed(trip *models.Trip) {
	if trip == nil {
		return
	}
	if !trip.IsReversed {
		return
	}
	// Swap IDs
	trip.Route.OriginID, trip.Route.DestinationID = trip.Route.DestinationID, trip.Route.OriginID
	// Swap Locations
	trip.Route.Origin, trip.Route.Destination = trip.Route.Destination, trip.Route.Origin
}

// HandleTripSnapshot processes incoming trip snapshot messages from the booking service
// and updates the trip's remaining seats. This also triggers SSE updates to connected clients.
func (s *TripService) HandleTripSnapshot(snapshot models.TripSnapshot) {
	log.Printf("[TripSnapshot] 📥 Received snapshot message: TripID=%s, Status=%s, LastUpdated=%s",
		snapshot.TripID, snapshot.TripStatus, snapshot.LastUpdated)
	log.Printf("[TripSnapshot] 📊 Capacity snapshot - Total: %d, Available: %d, Occupied: %d, Pending: %d",
		snapshot.Capacity.TotalSeats, snapshot.Capacity.AvailableSeats, snapshot.Capacity.OccupiedSeats, snapshot.Capacity.PendingPaymentSeats)

	// Parse trip ID from string to int64
	tripID, err := strconv.ParseInt(snapshot.TripID, 10, 64)
	if err != nil {
		log.Printf("[TripSnapshot] ❌ Invalid trip ID format: %s, error: %v", snapshot.TripID, err)
		return
	}

	log.Printf("[TripSnapshot] 🔍 Processing snapshot for trip %d - Available seats: %d, Occupied: %d, Pending: %d",
		tripID, snapshot.Capacity.AvailableSeats, snapshot.Capacity.OccupiedSeats, snapshot.Capacity.PendingPaymentSeats)

	// Fetch existing trip to compare and log changes
	existingTrip, err := s.tripRepo.GetByIDWithRelations(tripID)
	if err != nil {
		log.Printf("[TripSnapshot] ⚠️  Trip %d not found in database: %v - Creating with new remaining_seats", tripID, err)
		existingTrip = &models.Trip{ID: tripID}
	}

	// Log comparison if trip existed
	if existingTrip.ID != 0 {
		existingSeats := "nil"
		if existingTrip.RemainingSeats != nil {
			existingSeats = fmt.Sprintf("%d", *existingTrip.RemainingSeats)
		}
		log.Printf("[TripSnapshot] 📈 Trip %d seats change - Before: %s, After: %d, Delta: %d",
			tripID, existingSeats, snapshot.Capacity.AvailableSeats,
			snapshot.Capacity.AvailableSeats-func() int {
				if existingTrip.RemainingSeats != nil {
					return *existingTrip.RemainingSeats
				}
				return 0
			}())
	}

	// Update trip with remaining seats
	remainingSeats := snapshot.Capacity.AvailableSeats
	updates := map[string]interface{}{
		"remaining_seats": remainingSeats,
		"updated_at":      time.Now(),
	}

	log.Printf("[TripSnapshot] 💾 Updating database - Trip: %d, Setting remaining_seats to: %d", tripID, remainingSeats)

	if err := s.tripRepo.UpdateProgress(tripID, updates); err != nil {
		log.Printf("[TripSnapshot] ❌ Failed to update trip %d remaining seats in database: %v", tripID, err)
		return
	}

	log.Printf("[TripSnapshot] ✅ Database update successful - Trip: %d, remaining_seats: %d", tripID, remainingSeats)

	// Get the updated trip to send via SSE
	trip, err := s.tripRepo.GetByIDWithRelations(tripID)
	if err != nil {
		log.Printf("[TripSnapshot] ❌ Failed to fetch updated trip %d after update: %v", tripID, err)
		return
	}

	log.Printf("[TripSnapshot] 📋 Verified database update - Trip: %d, RemainingSeats from DB: %v", tripID, trip.RemainingSeats)

	// Send SSE update to connected clients using standard 'updated' event
	if s.sseService != nil {
		event := models.TripEventMessage{
			Event: "updated",
			Data:  *trip,
		}
		log.Printf("[TripSnapshot] 📡 Broadcasting SSE 'updated' event for trip %d to connected clients", tripID)
		s.sseService.BroadcastTripEventToSessions(event)
		log.Printf("[TripSnapshot] ✅ SSE broadcast complete for trip %d", tripID)
	} else {
		log.Printf("[TripSnapshot] ⚠️  SSE service is nil, cannot broadcast for trip %d", tripID)
	}

	// Log the trip to database if logging is enabled
	if s.tripLogService != nil {
		log.Printf("[TripSnapshot] 📝 Logging trip %d snapshot to trip_logs", tripID)
		if _, err := s.tripLogService.LogTripUpdate(trip, "snapshot_update"); err != nil {
			log.Printf("[TripSnapshot] ⚠️  Failed to log trip %d to trip_logs: %v", tripID, err)
		} else {
			log.Printf("[TripSnapshot] ✅ Trip %d snapshot logged to trip_logs", tripID)
		}
	} else {
		log.Printf("[TripSnapshot] ⚠️  Trip log service is nil, cannot log for trip %d", tripID)
	}

	log.Printf("[TripSnapshot] ✅ Snapshot processing complete for trip %d", tripID)
}
