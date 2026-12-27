// Walking -- keeps the player's speed over a frame that is too short to measure.
//
// After every move the game replaces its speed by the one the engine measured, distance / frame
// time (MouseCharacterController.ClampVelocity), so that a wall takes the speed away. On Android
// Unity takes the time from the screen's refreshes, and two frames can get the same one: the
// second then lasts 0.01 ms, the engine measures next to nothing over it, and the game took that
// for a wall. With that in every second frame the player crept at 0.3 m/s instead of 8, in every
// tenth at 1.7, however far the stick was pushed.
//
// So the patcher sends ClampVelocity here (patches.txt), and such a frame leaves the speed alone.
using UnityEngine;

namespace MouseDroid
{
    public static class Walking
    {
        const float ShortestFrame = 0.0005f;    // seconds
        // Metres a second. Stepping off a moving platform adds its last movement / frame time, which
        // over a frame this short is hundreds: not kept. The game's fastest move, the dash, is 40.
        const float FastestMove = 60f;

        // Once for x and once for z: the speed the player was moved with, and the measured one.
        public static float ClampVelocity(float current, float actual)
        {
            if (Time.deltaTime < ShortestFrame && Mathf.Abs(current) < FastestMove) return current;
            return Mathf.Sign(current) == Mathf.Sign(actual) ? actual : 0f;
        }
    }
}
