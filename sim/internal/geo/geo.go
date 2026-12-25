// Package geo has the little map maths the simulated riders need.
package geo

import (
	"math"
	"math/rand/v2"
)

const (
	earthRadiusM    = 6_371_008.8
	metersPerDegree = math.Pi / 180 * earthRadiusM
)

// Point is a position in degrees. The `json` tags are the field names on the wire.
type Point struct {
	Lat float64 `json:"lat"`
	Lng float64 `json:"lng"`
}

func radians(deg float64) float64 { return deg * math.Pi / 180 }

// Distance is the straight-line distance in metres (haversine).
func Distance(a, b Point) float64 {
	dLat, dLng := radians(b.Lat-a.Lat), radians(b.Lng-a.Lng)
	h := math.Pow(math.Sin(dLat/2), 2) +
		math.Cos(radians(a.Lat))*math.Cos(radians(b.Lat))*math.Pow(math.Sin(dLng/2), 2)
	return 2 * earthRadiusM * math.Asin(math.Min(1, math.Sqrt(h)))
}

// Move goes up to meters from one point towards another. It returns the new position and the metres
// left over: more than zero only when the target was reached before they ran out.
func Move(from, to Point, meters float64) (Point, float64) {
	total := Distance(from, to)
	if meters >= total {
		return to, meters - total
	}
	part := meters / total
	return Point{from.Lat + (to.Lat-from.Lat)*part, from.Lng + (to.Lng-from.Lng)*part}, 0
}

// RandomNear is a random point at most radius metres from center, evenly spread over the circle.
func RandomNear(center Point, radius float64) Point {
	r := radius * math.Sqrt(rand.Float64())
	angle := rand.Float64() * 2 * math.Pi
	return Point{
		Lat: center.Lat + r*math.Cos(angle)/metersPerDegree,
		Lng: center.Lng + r*math.Sin(angle)/(metersPerDegree*math.Cos(radians(center.Lat))),
	}
}
