#pragma once

#include "routing/track_router.hpp"

#include "kml/types.hpp"

#include <compare>
#include <optional>

class Track;

struct TrackSourcePosition
{
  size_t m_line = 0;
  size_t m_segment = 0;
  double m_fraction = 0.0;

  auto operator<=>(TrackSourcePosition const &) const = default;
  double GetDistanceMeters(Track const & track) const;
};

// Resolve the selected source occurrence using both its coordinate and finite chart distance.
std::optional<TrackSourcePosition> ResolveTrackEntry(Track const & track, m2::PointD const & selectedPoint,
                                                     double distanceFromBeginningM);

// The caller supplies a finite distance in [0, track length]. A gap uses the preceding section.
TrackSourcePosition ResolveTrackEntryAt(Track const & track, double distanceFromBeginningM);

// Whether horizontal geometry remains in the requested direction from a valid source position, without preparing stops.
bool HasRemainingTrackGeometry(kml::MultiGeometry const & geometry, TrackSourcePosition const & entry,
                               bool reverse = false);

// The connected source endpoint in the requested direction, stopping at a gap.
TrackSourcePosition GetTrackSectionEnd(kml::MultiGeometry const & geometry, size_t line, bool reverse);

// Reverse from the same entry when usable. Near a loop trailhead start a full lap at the current destination.
std::optional<TrackSourcePosition> GetReverseTrackEntry(Track const & track, TrackSourcePosition const & entry,
                                                        TrackSourcePosition const & destination);

// Prepare the connected remainder and its stops in travel order, preserving altitude availability.
// Returns nullopt for an empty remainder, or writes the reached source endpoint if requested.
std::optional<routing::TrackFollowingData> BuildTrackFollowingData(kml::TrackData const & source,
                                                                   TrackSourcePosition const & entry,
                                                                   bool reverse = false,
                                                                   TrackSourcePosition * destination = nullptr);

// Prefix sums over the connected section in travel order. Missing elevation anywhere in a leg
// leaves its ascent/descent unknown. Distances are measured from the captured entry.
struct HikingLeg
{
  double m_distance = 0;
  double m_ascent = -1;
  double m_descent = -1;
};

class HikingProfile
{
public:
  explicit HikingProfile(kml::TrackGeometry const & points);
  HikingLeg Leg(double fromM, double toM) const;
  double Length() const { return m_points.back().m_distance; }
  std::optional<double> Turnaround() const { return m_turnaround; }

private:
  struct Sample
  {
    double m_distance, m_ascent, m_descent, m_missing;
  };
  Sample At(double distance) const;
  std::vector<Sample> m_points;
  std::optional<double> m_turnaround;
};
