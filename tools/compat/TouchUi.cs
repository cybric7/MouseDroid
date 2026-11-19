// TouchUi -- lets a finger use the game's menus.
//
// MOUSE's UI input module points and clicks with <Mouse> and <Pen> only: the PC
// build never needed a touchscreen, so a tap on a menu item does nothing. The
// InputSystem's UI module handles touches fine once its point and click actions are
// bound to them, which are the bindings Unity's own default UI actions carry. They
// are added here to whatever actions asset the active module uses.
//
// A finger is also a pointer for the game's own menu logic. MOUSE has two menu modes:
// "mouse navigation" (nothing is kept selected, lists stay where they were scrolled)
// and controller navigation, where every frame something must be selected and the
// list scrolls to it. It picks the mode from the last device used, and a touchscreen
// is not on its list -- so with the on-screen gamepad the last device, a tap on a
// setting's arrow lost the selection, the first row was selected again and the page
// jumped back to the top, and a dragged list was pulled back the same way. Each touch
// the game sees therefore switches it to mouse navigation (InputManager, reached by
// reflection: this assembly knows no game types); the next gamepad button switches back.
using System.Collections.Generic;
using UnityEngine;
using UnityEngine.EventSystems;
using UnityEngine.InputSystem;
using UnityEngine.InputSystem.UI;

namespace MouseDroid
{
    public static class TouchUi
    {
        static readonly HashSet<int> _done = new HashSet<int>();
        static bool _touching;
        static System.Type _inputManager;
        static System.Reflection.MethodInfo _setMouseNavigation;
        static Object _manager;
        static readonly object[] True = { true };

        // Every input update (Pad.Tick).
        public static void Tick()
        {
            var screen = Touchscreen.current;
            bool touching = screen != null && screen.primaryTouch.press.isPressed;
            if (touching == _touching) return;
            _touching = touching;
            if (touching) MouseNavigation();
        }

        static void MouseNavigation()
        {
            try
            {
                if (_setMouseNavigation == null)
                {
                    _inputManager = System.Type.GetType("InputManager, Mouse");
                    if (_inputManager == null) return;
                    _setMouseNavigation = _inputManager.GetMethod("SetMouseNavigationEnabled");
                    if (_setMouseNavigation == null) return;
                }
                if (_manager == null) _manager = Object.FindFirstObjectByType(_inputManager);
                if (_manager != null) _setMouseNavigation.Invoke(_manager, True);
            }
            catch (System.Exception e)
            {
                Debug.LogError("[MouseDroid] touch ui: " + e);
            }
        }

        // Called about once a second (DiagBehaviour): event systems come and go with scenes.
        public static void Check()
        {
            var es = EventSystem.current;
            if (es == null) return;
            var module = es.currentInputModule as InputSystemUIInputModule;
            if (module == null) return;
            if (!_done.Add(module.GetInstanceID())) return;
            try
            {
                bool a = Add(module.point, "<Touchscreen>/touch*/position");
                bool b = Add(module.leftClick, "<Touchscreen>/touch*/press");
                Debug.LogWarning("[MouseDroid] touch ui: " + module.name + " point " + (a ? "bound" : "kept") + ", click " + (b ? "bound" : "kept"));
            }
            catch (System.Exception e)
            {
                Debug.LogError("[MouseDroid] touch ui: " + e);
            }
        }

        static bool Add(InputActionReference reference, string path)
        {
            var action = reference != null ? reference.action : null;
            if (action == null) return false;
            foreach (var binding in action.bindings)
                if (binding.path == path) return false;
            // Bindings cannot change while anything in the action's map is enabled.
            var map = action.actionMap;
            var enabled = new List<InputAction>();
            if (map != null)
            {
                foreach (var other in map.actions)
                    if (other.enabled) enabled.Add(other);
                map.Disable();
            }
            else if (action.enabled) { enabled.Add(action); action.Disable(); }
            action.AddBinding(path);
            foreach (var other in enabled) other.Enable();
            return true;
        }
    }
}
