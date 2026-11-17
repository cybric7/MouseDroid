"""test_convert over bundles listed in a file (one path per line); avoids the command-line limit."""
import sys, runpy
lst = open(sys.argv[3]).read().split()
sys.argv = [sys.argv[0], sys.argv[1], sys.argv[2]] + lst
runpy.run_path(__file__.replace('test_bundles.py', 'test_convert.py'), run_name='__main__')
