Pod::Spec.new do |s|
  s.name             = 'alp_ar_range'
  s.version          = '0.0.1'
  s.summary          = 'ARKit plate session for the Shooting range game.'
  s.homepage         = 'https://github.com/alpvengers/mobile_app'
  s.license          = { :type => 'Proprietary' }
  s.author           = { 'Alpvengers' => 'dev@alpvengers.com' }
  s.source           = { :path => '.' }
  s.source_files     = 'Classes/**/*'
  s.dependency 'Flutter'
  s.frameworks       = 'ARKit', 'SceneKit'
  s.platform         = :ios, '15.0'
  s.swift_version    = '5.0'
  s.pod_target_xcconfig = { 'DEFINES_MODULE' => 'YES' }
end
