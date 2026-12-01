#include "Track.hpp"

#include "app/organicmaps/sdk/Framework.hpp"
#include "app/organicmaps/sdk/bookmarks/data/ElevationInfo.hpp"
#include "app/organicmaps/sdk/bookmarks/data/Metadata.hpp"
#include "app/organicmaps/sdk/bookmarks/data/TrackStatistics.hpp"
#include "app/organicmaps/sdk/core/jni_helper.hpp"
#include "app/organicmaps/sdk/util/Distance.hpp"

#include "drape/color.hpp"

#include <cmath>
#include <limits>

namespace
{
jobjectArray BuildTrackCandidatesArray(JNIEnv * env, place_page::Info const & info)
{
  auto const & candidates = info.GetTrackCandidates();
  if (candidates.empty())
    return nullptr;

  jni::TScopedLocalClassRef candidateClazz(
      env, env->FindClass("app/organicmaps/sdk/bookmarks/data/TrackSelectionCandidate"));
  static jmethodID const candidateCtor = jni::GetConstructorID(env, candidateClazz.get(), "(JLjava/lang/String;IZ)V");

  jobjectArray result = env->NewObjectArray(static_cast<jsize>(candidates.size()), candidateClazz.get(), nullptr);

  auto const isRelationTrack = info.IsRelationTrack();
  auto const selectedTrackId = info.GetTrackId();
  auto const & selectedRelationId = info.GetTrackRelationId();
  for (size_t i = 0; i < candidates.size(); ++i)
  {
    auto const & c = candidates[i];
    bool const isSelected = isRelationTrack ? c.m_relationId == selectedRelationId : c.m_trackId == selectedTrackId;
    jni::TScopedLocalRef title(env, jni::ToJavaStringWithSupplementalCharsFix(env, c.m_title));
    jni::TScopedLocalRef candidate(
        env, env->NewObject(candidateClazz.get(), candidateCtor, static_cast<jlong>(c.m_trackId), title.get(),
                            static_cast<jint>(c.m_color.GetARGB()), static_cast<jboolean>(isSelected)));
    env->SetObjectArrayElement(result, static_cast<jsize>(i), candidate.get());
  }
  return result;
}
}  // namespace

jobject CreateTrack(JNIEnv * env, place_page::Info const & info, jni::TScopedLocalObjectArrayRef const & jrawTypes,
                    jni::TScopedLocalRef const & routingPointInfo)
{
  // clang-format off
  static jmethodID const ctorId = jni::GetConstructorID(env, g_trackClazz,
    "("
    "J"                                               // categoryId
    "J"                                               // trackId
    "Z"                                               // isRelationTrack
    "Ljava/lang/String;"                              // title
    "Ljava/lang/String;"                              // secondaryTitle
    "Ljava/lang/String;"                              // subtitle
    "Ljava/lang/String;"                              // address
    "Lapp/organicmaps/sdk/routing/RoutePointInfo;"    // routePointInfo
    "I"                                               // openingMode
    "Ljava/lang/String;"                              // wikiArticle
    "Ljava/lang/String;"                              // osmDescription
    "[Ljava/lang/String;"                             // rawTypes
    "I"                                               // color
    "Lapp/organicmaps/sdk/util/Distance;"             // length
    "D"                                               // lat
    "D"                                               // lon
    "[Lapp/organicmaps/sdk/bookmarks/data/TrackSelectionCandidate;"  // candidates
    "Z"                                               // visible
    ")V"
  );
  // clang-format on

  auto const trackId = info.GetTrackId();
  auto const track = frm()->GetBookmarkManager().GetTrack(trackId);
  ms::LatLon const ll = info.GetLatLon();
  jni::TScopedLocalObjectArrayRef candidatesArray(env, BuildTrackCandidatesArray(env, info));
  // clang-format off
  jobject mapObject = env->NewObject(g_trackClazz, ctorId,
    static_cast<jlong>(info.GetBookmarkCategoryId()),
    static_cast<jlong>(trackId),
    static_cast<jboolean>(info.IsRelationTrack()),
    jni::ToJavaStringWithSupplementalCharsFix(env, info.GetTitle()),
    jni::ToJavaStringWithSupplementalCharsFix(env, info.GetSecondaryTitle()),
    jni::ToJavaStringWithSupplementalCharsFix(env, info.GetSubtitle()),
    jni::ToJavaStringWithSupplementalCharsFix(env, info.GetSecondarySubtitle()),
    routingPointInfo.get(),
    info.GetOpeningMode(),
    jni::ToJavaString(env, info.GetWikiDescription()),
    jni::ToJavaString(env, info.GetOSMDescription()),
    jrawTypes.get(),
    track->GetColor(0).GetARGB(),
    ToJavaDistance(env, platform::Distance::CreateFormatted(track->GetLengthMeters())),
    static_cast<jdouble>(ll.m_lat),
    static_cast<jdouble>(ll.m_lon),
    candidatesArray.get(),
    static_cast<jboolean>(track->IsVisible())
  );
  // clang-format on

  if (info.HasMetadata())
    InjectMetadata(env, g_mapObjectClazz, mapObject, info);
  return mapObject;
}

extern "C"
{
JNIEXPORT jstring Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetDescription(JNIEnv * env, jclass, jlong id)
{
  return jni::ToJavaString(env, frm()->GetBookmarkManager().GetTrack(static_cast<kml::TrackId>(id))->GetDescription());
}

JNIEXPORT jdoubleArray Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetForecastPoints(JNIEnv * env, jclass,
                                                                                             jlong id)
{
  auto const * track = frm()->GetBookmarkManager().GetTrack(id);
  if (!track)
    return env->NewDoubleArray(0);
  auto const & lines = track->GetData().m_geometry.m_lines;
  auto const & lengths = track->GetCumulativeLengths();
  bool const hasProfile = track->GetElevationInfo() != nullptr;
  double const length = track->GetLengthMeters();
  // Cache at most eleven extra samples along the track for an offline profile cursor.
  int const intervals = std::clamp(static_cast<int>(std::ceil(length / 5000.0)), 1, 12);
  std::vector<jdouble> samples(4 * (intervals + 2), std::numeric_limits<double>::quiet_NaN());
  auto const set = [&](size_t index, geometry::PointWithAltitude const & point, double distance)
  {
    auto const ll = mercator::ToLatLon(point.GetPoint());
    samples[index] = ll.m_lat;
    samples[index + 1] = ll.m_lon;
    if (hasProfile && point.GetAltitude() != geometry::kInvalidAltitude)
      samples[index + 2] = point.GetAltitude();
    samples[index + 3] = distance;
  };
  set(0, lines.front().front(), 0.0);
  set(8, lines.back().back(), length);
  for (int i = 1; i < intervals; ++i)
  {
    double const distance = length * i / intervals;
    set(4 * (2 + i), geometry::PointWithAltitude(track->GetPoint(distance), geometry::kInvalidAltitude), distance);
  }
  auto highest = geometry::kInvalidAltitude;
  if (hasProfile)
  {
    for (size_t i = 0; i < lines.size(); ++i)
      for (size_t j = 0; j < lines[i].size(); ++j)
        if (lines[i][j].GetAltitude() > highest)
        {
          highest = lines[i][j].GetAltitude();
          set(4, lines[i][j], lengths[i][j]);
        }
  }
  auto result = env->NewDoubleArray(samples.size());
  env->SetDoubleArrayRegion(result, 0, samples.size(), samples.data());
  return result;
}

JNIEXPORT jobject Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetElevationInfo(JNIEnv * env, jclass, jlong id)
{
  auto const * track = frm()->GetBookmarkManager().GetTrack(id);
  auto const * info = track->GetElevationInfo();
  return (info ? ToJavaElevationInfo(env, *info) : nullptr);
}

JNIEXPORT jobject Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetStatistics(JNIEnv * env, jclass, jlong id)
{
  auto const [stats, elevation] = frm()->GetBookmarkManager().GetTrack(id)->GetStatisticsAndElevationInfo();
  return ToJavaTrackStatistics(env, stats, elevation != nullptr);
}

JNIEXPORT jdoubleArray Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetElevationActivePointCoordinates(
    JNIEnv * env, jclass, jlong trackId)
{
  auto const & trackInfo = frm()->GetBookmarkManager().GetTrackSelectionInfo(trackId);
  auto const latlon = mercator::ToLatLon(trackInfo.m_trackPoint);
  jdoubleArray result = env->NewDoubleArray(2);
  jdouble coords[] = {latlon.m_lat, latlon.m_lon};
  env->SetDoubleArrayRegion(result, 0, 2, coords);
  return result;
}

JNIEXPORT void Java_app_organicmaps_sdk_bookmarks_data_Track_nativeSetParams(JNIEnv * env, jclass, jlong id,
                                                                             jstring name, jint color, jstring descr)
{
  auto const title = jni::ToNativeString(env, name);
  auto const description = jni::ToNativeString(env, descr);
  auto edit = frm()->GetBookmarkManager().GetEditSession();
  auto * track = edit.GetTrackForEdit(static_cast<kml::TrackId>(id));
  CHECK(track, ("Invalid track id:", id));
  track->SetName(title);
  track->SetDescription(description);
  track->SetColor(dp::Color::FromARGB(static_cast<uint32_t>(color)));
}

JNIEXPORT void Java_app_organicmaps_sdk_bookmarks_data_Track_nativeChangeColor(JNIEnv *, jclass, jlong id, jint color)
{
  g_framework->ChangeTrackColor(static_cast<kml::TrackId>(id), dp::Color::FromARGB(static_cast<uint32_t>(color)));
}

JNIEXPORT void Java_app_organicmaps_sdk_bookmarks_data_Track_nativeChangeCategory(JNIEnv *, jclass, jlong oldCat,
                                                                                  jlong newCat, jlong trackId)
{
  g_framework->MoveTrack(static_cast<kml::TrackId>(trackId), static_cast<kml::MarkGroupId>(oldCat),
                         static_cast<kml::MarkGroupId>(newCat));
}

JNIEXPORT jdouble Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetElevationCurPositionDistance(JNIEnv *, jclass,
                                                                                                      jlong trackId)
{
  auto const & bm = frm()->GetBookmarkManager();
  return static_cast<jdouble>(bm.GetElevationMyPosition(static_cast<kml::TrackId>(trackId)));
}

JNIEXPORT jdouble Java_app_organicmaps_sdk_bookmarks_data_Track_nativeGetElevationActivePointDistance(JNIEnv *, jclass,
                                                                                                      jlong trackId)
{
  auto & bm = frm()->GetBookmarkManager();
  return static_cast<jdouble>(bm.GetElevationActivePoint(static_cast<kml::TrackId>(trackId)));
}
}  // extern "C"
