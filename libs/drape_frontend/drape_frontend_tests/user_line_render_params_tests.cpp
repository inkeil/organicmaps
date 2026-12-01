#include "testing/testing.hpp"

#include "drape_frontend/user_mark_shapes.hpp"

#include <vector>

namespace user_line_render_params_tests
{
void AddLine(df::UserLineRenderParams & params, std::vector<m2::PointD> const & points)
{
  params.AddSpline({points.begin(), points.end()});
}

UNIT_TEST(UserLineRenderParams_SkipsUnrenderableLines)
{
  for (auto const & points :
       std::vector<std::vector<m2::PointD>>{{}, {{0, 0}}, {{0, 0}, {0, 0}}, {{0, 0}, {1e-8, 0}, {0, 0}}})
  {
    df::UserLineRenderParams params;
    AddLine(params, points);
    TEST(params.m_splines.empty(), (points));
  }
}

UNIT_TEST(UserLineRenderParams_NormalizesConsecutivePositions)
{
  df::UserLineRenderParams params;
  AddLine(params, {{0, 0}, {0, 0}, {1e-8, 0}, {1, 0}, {1, 0}, {1, 1}, {1, 1}});
  TEST_EQUAL(params.m_splines.size(), 1, ());
  TEST_EQUAL(params.m_splines.front().m_geometry->GetPath(), (std::vector<m2::PointD>{{0, 0}, {1, 0}, {1, 1}}), ());
  TEST_ALMOST_EQUAL_ABS(params.m_splines.front().m_geometry->GetLength(), 2.0, 1e-12, ());
}

UNIT_TEST(UserLineRenderParams_PreservesLoopsAndDisconnectedSections)
{
  df::UserLineRenderParams params;
  AddLine(params, {{0, 0}, {1, 0}, {0, 0}});
  AddLine(params, {});
  AddLine(params, {{10, 0}, {10, 0}});
  AddLine(params, {{20, 0}, {21, 0}});
  TEST_EQUAL(params.m_splines.size(), 2, ());
  TEST_EQUAL(params.m_splines[0].m_geometry->GetPath(), (std::vector<m2::PointD>{{0, 0}, {1, 0}, {0, 0}}), ());
  TEST_EQUAL(params.m_splines[1].m_geometry->GetPath(), (std::vector<m2::PointD>{{20, 0}, {21, 0}}), ());
}

UNIT_TEST(UserLineRenderParams_SlopeUsesTravelDirectionAndEarthDistance)
{
  df::UserLineRenderParams params;
  auto const a = mercator::FromLatLon(60.0, 20.0);
  auto const b = mercator::FromLatLon(60.0, 20.002);
  double const grade = 10.0 / mercator::DistanceOnEarth(a, b);
  params.AddSpline({{a, -10}, {b, 0}});
  params.AddSpline({{b, 0}, {a, -10}});
  params.AddSpline({{a, 1500}, {b, 1500}});

  TEST_EQUAL(params.m_splines.size(), 3, ());
  for (size_t i = 0; i < 3; ++i)
  {
    auto const & grades = params.m_splines[i].m_grades;
    TEST_EQUAL(grades.size(), 2, ());
    double const expected[] = {grade, -grade, 0};
    for (float g : grades)
      TEST_ALMOST_EQUAL_ABS(double(g), expected[i], 1e-6, ());
  }
}

UNIT_TEST(UserLineRenderParams_MissingHeightsAndUndirectedTracks)
{
  df::UserLineRenderParams params;
  params.AddSpline(
      {{{0, 0}, 100}, {{0.001, 0}, 120}, {{0.002, 0}, geometry::kInvalidAltitude}, {{0.003, 0}, 10}, {{0.004, 0}, 0}});
  TEST_EQUAL(params.m_splines.size(), 3, ());
  TEST_GREATER(params.m_splines[0].m_grades.front(), 0, ());
  TEST(params.m_splines[1].m_grades.empty(), ());
  TEST_EQUAL(params.m_splines[1].m_geometry->GetSize(), 3, ());
  TEST_LESS(params.m_splines[2].m_grades.front(), 0, ());

  AddLine(params, {{1, 0}, {2, 0}});
  TEST(params.m_splines.back().m_grades.empty(), ());
  params.m_hasDirection = false;
  params.AddSpline({{{3, 0}, 100}, {{4, 0}, 200}});
  TEST(params.m_splines.back().m_grades.empty(), ());
}

UNIT_TEST(UserLineRenderParams_SparseCrestAndDuplicateSamples)
{
  df::UserLineRenderParams params;
  params.AddSpline({{{0, 0}, 100}, {{0, 0}, 100}, {{0.001, 0}, 120}, {{0.002, 0}, 100}});
  auto const & line = params.m_splines.front();
  TEST_EQUAL(line.m_grades.size(), line.m_geometry->GetSize(), ());
  TEST_GREATER(line.m_grades.front(), 0.15f, ());
  TEST_LESS(line.m_grades.back(), -0.15f, ());
  auto const & path = line.m_geometry->GetPath();
  for (size_t i = 0; i < path.size(); ++i)
    if (path[i].x == 0.001)
      TEST_ALMOST_EQUAL_ABS(line.m_grades[i], 0.0f, 1e-5f, ());
}
}  // namespace user_line_render_params_tests
