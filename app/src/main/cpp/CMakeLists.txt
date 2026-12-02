cmake_minimum_required(VERSION 3.22.1)
project(usbdevfs C)

add_library(usbdevfs SHARED usbdevfs.c)
target_link_libraries(usbdevfs log)
