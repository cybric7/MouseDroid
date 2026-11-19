// TouchUi -- lets a finger use the game's menus.
//
// MOUSE's UI input module points and clicks with <Mouse> and <Pen> only: the PC
// build never needed a touchscreen, so a tap on a menu item does nothing. The
// InputSystem's UI module handles touches fine once its point and click actions are
// bound to them, which are the bindings Unity's own default UI actions carry. They
// are added here to whatever actions asset the active module uses.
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
