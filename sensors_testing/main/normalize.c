#include "normalize.h"
#include "measure.h"
#include <math.h>

static bool quaternion_is_valid(imu_data imu)
{
    const float norm2 = imu.quat.x * imu.quat.x +
                        imu.quat.y * imu.quat.y +
                        imu.quat.z * imu.quat.z +
                        imu.quat.w * imu.quat.w;
    // w=0 jest dozwolone (obrot o 180 stopni).
    return isfinite(norm2) && norm2 > 0.99f && norm2 < 1.01f;
}

// Przyjmujemy q jako obrot z ukladu lokalnego do globalnego.
// Sprawdzic na plytce, czy orientacja SFLP odpowiada tej konwencji.
static vector3d_t rotate_vector_by_quaternion(vector3d_t v, imu_data imu)
{
    const float qx = imu.quat.x;
    const float qy = imu.quat.y;
    const float qz = imu.quat.z;
    const float qw = imu.quat.w;
    const float tx = 2.0f * (qy * v.z - qz * v.y);
    const float ty = 2.0f * (qz * v.x - qx * v.z);
    const float tz = 2.0f * (qx * v.y - qy * v.x);

    return (vector3d_t){
        .x = v.x + qw * tx + qy * tz - qz * ty,
        .y = v.y + qw * ty + qz * tx - qx * tz,
        .z = v.z + qw * tz + qx * ty - qy * tx
    };
}

global_data_t convert_to_global_frame(void)
{
    vector3d_t h3lis = accel_get_calibrated();
    imu_data raw_imu = imu_get();

    vector3d_t imu = {
        .x = raw_imu.accel.x,
        .y = raw_imu.accel.y,
        .z = raw_imu.accel.z
    };

    vector3d_t gyro = {
        .x = raw_imu.gyro.x,
        .y = raw_imu.gyro.y,
        .z = raw_imu.gyro.z
    };

    global_data_t global = {0};
    float lat = 0.0f, lon = 0.0f;
    bool fix = false;
    get_last_gps_data(&lat, &lon, &fix);
    global.latitude = lat;
    global.longitude = lon;
    global.gps_fix = fix;

    // Stosujemy ten sam obrot do obu NIEZALEZNYCH wektorow pomiarowych.
    if (quaternion_is_valid(raw_imu)) {
        global.accel_h3lis = rotate_vector_by_quaternion(h3lis, raw_imu);
        global.accel_imu   = rotate_vector_by_quaternion(imu, raw_imu);
        global.gyro        = rotate_vector_by_quaternion(gyro, raw_imu);
    } else {
        // Brak orientacji: oba wektory pozostaja w ukladzie lokalnym.
        global.accel_h3lis = h3lis;
        global.accel_imu   = imu;
        global.gyro        = gyro;
    }
    return global;
}
